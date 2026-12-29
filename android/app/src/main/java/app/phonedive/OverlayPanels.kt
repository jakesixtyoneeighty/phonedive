package app.phonedive

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.provider.Settings
import android.text.BidiFormatter
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Only one interactive sheet can own focus. An approval takes priority over transcripts and the composer. */
internal class OverlayPanels(private val svc: AgentService, private val onChange: () -> Unit) {
    private enum class Kind { ANSWER, COMMAND, CONFIRM }
    private val wm = svc.getSystemService(WindowManager::class.java)
    private val d = svc.resources.displayMetrics.density
    private fun dp(value: Int) = svc.dip(value)
    private val touchSize = dp(MojoSize.TARGET)
    private val ui get() = Strings.of(svc, svc.prefs)
    private var kind: Kind? = null
    private var panel: View? = null
    private val approval = OverlayApproval()
    private var answerStatus: TextView? = null
    private var answerMic: ImageButton? = null
    val isOpen get() = panel != null
    var approvalHeightPx = 0
        private set

    // A floating window reports only the part of an inset that intersects its own frame.
    // Use display coordinates from the full-screen annotation layer and WindowMetrics instead.
    private var displayInsets: WindowInsets? = null
    private data class Area(val width: Int, val height: Int, val top: Int, val bottom: Int) {
        val available get() = (height - top - bottom).coerceAtLeast(1)
    }
    private lateinit var area: Area

    fun onDisplayInsets(insets: WindowInsets?) {
        displayInsets = insets
        panel?.requestApplyInsets()
    }

    private fun safeArea(next: Kind): Area {
        val metrics = wm.maximumWindowMetrics
        val bounds = metrics.bounds
        val insets = metrics.windowInsets
        val bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or
            WindowInsets.Type.displayCutout() or WindowInsets.Type.mandatorySystemGestures())
        val buttons = insets.getInsetsIgnoringVisibility(WindowInsets.Type.tappableElement())
        val minNav = when {
            buttons.bottom > 0 || bars.bottom >= dp(40) -> dp(48)
            bars.bottom > 0 -> dp(24)
            buttons.left > 0 || buttons.right > 0 -> 0
            else -> dp(48) // Some accessibility windows receive no navigation bar insets.
        }
        val nav = maxOf(bars.bottom, minNav)
        val top = maxOf(bars.top, dp(24))
        val keyboard = maxOf(insets.getInsets(WindowInsets.Type.ime()).bottom,
            displayInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0)
        // A non-focusable review can sit over an underlying app's keyboard when landscape
        // leaves too little space to read the action and reach both decision buttons.
        val ime = if (next == Kind.CONFIRM) minOf(keyboard, bounds.height() - top - dp(280)) else keyboard
        val bottom = maxOf(nav, ime)
        val gap = dp(if (bounds.height() - top - bottom < dp(320)) 4 else 16)
        val width = bounds.width() - 2 * maxOf(bars.left, bars.right) - dp(24)
        return Area(width.coerceIn(1, dp(480)), bounds.height(), top + gap, bottom + gap)
    }

    private fun place(params: LayoutParams) {
        params.width = area.width
        params.y = if (params.gravity and Gravity.VERTICAL_GRAVITY_MASK == Gravity.TOP) area.top else area.bottom
    }

    private fun remove(expected: Kind): Boolean {
        if (kind != expected) return false
        dismiss()
        return true
    }

    fun hideAnswer() = remove(Kind.ANSWER)
    fun hideCommand() = remove(Kind.COMMAND)
    fun hideConfirm(owner: Any?) = approval.dismiss(owner) && remove(Kind.CONFIRM)

    fun dismiss() {
        val old = panel ?: return
        approval.dismiss()
        answerStatus = null
        answerMic = null
        panel = null
        kind = null
        approvalHeightPx = 0
        overlayWindow("dismiss panel") { wm.removeView(old) }
        onChange()
    }

    private fun present(box: View, next: Kind, params: LayoutParams, fit: (Int) -> Unit = {}): Boolean {
        dismiss()
        area = safeArea(next)
        place(params)
        fit(area.available)
        box.setOnApplyWindowInsetsListener { _, insets ->
            // Relayout outside the insets dispatch, only when the safe area itself changes.
            box.post {
                if (panel !== box) return@post
                val updated = safeArea(next)
                if (area == updated) return@post
                area = updated
                place(params)
                fit(area.available)
                box.requestLayout()
                overlayWindow("fit panel") { wm.updateViewLayout(box, params) }
            }
            insets
        }
        if (next == Kind.CONFIRM) {
            val location = IntArray(2)
            box.viewTreeObserver.addOnPreDrawListener {
                if (panel === box) {
                    box.getLocationOnScreen(location)
                    val occupied = (area.height - location[1]).coerceIn(0, area.height)
                    if (approvalHeightPx != occupied) {
                        approvalHeightPx = occupied
                        onChange()
                    }
                }
                true
            }
        }
        if (!overlayWindow("show ${next.name.lowercase()}") { wm.addView(box, params) }) return false
        panel = box
        kind = next
        onChange()
        return true
    }

    private fun params(label: Int, top: Boolean = false) = LayoutParams(
        LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
        LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = (if (top) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
        // Our offsets already include bars, cutouts and the keyboard. Do not apply them twice.
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        title = ui.getString(R.string.overlay_title_fmt, ui.getString(label))
        softInputMode = LayoutParams.SOFT_INPUT_ADJUST_NOTHING
    }

    private fun row() = LinearLayout(svc).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun column() = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL }
    private fun full(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    private fun flex(end: Int = 0) = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(end) }

    /** Limit the scrolling body so large text never pushes the action buttons off screen. */
    private fun sheet(title: Int, heightFraction: Float) = object : LinearLayout(svc) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                svc.agent.userTouched()
                return false
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = minOf(area.available, (area.height * heightFraction).toInt())
            val max = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap
                else minOf(cap, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST))
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = ui.resources.configuration.layoutDirection
        accessibilityPaneTitle = ui.getString(title)
        setPadding(dp(14), dp(10), dp(14), dp(14))
        background = mojoShape(d, MojoPalette.SHEET, 16f, MojoPalette.LINE)
    }

    private fun textLabel(value: String, size: Float, bold: Boolean = false) = TextView(svc).apply {
        text = value
        textSize = size
        setTextColor(if (bold) MojoPalette.PAPER else MojoPalette.SECONDARY)
        typeface = if (bold) MojoType.strong else MojoType.body
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
    }

    private fun button(label: Int, fill: Int = MojoPalette.FIELD, action: () -> Unit) = Button(svc).apply {
        text = ui.getString(label)
        isAllCaps = false
        textSize = MojoType.BODY
        setTextColor(MojoPalette.PAPER)
        typeface = MojoType.strong
        minWidth = touchSize
        minHeight = touchSize
        stateListAnimator = null
        backgroundTintList = null
        background = svc.mojoButton(fill)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { action() }
    }

    fun stopButton() = button(R.string.btn_stop_session, MojoPalette.FILL) { svc.endSession("overlay") }.apply {
        contentDescription = ui.getString(R.string.overlay_stop)
        isSingleLine = true
        setPadding(dp(14), dp(6), dp(14), dp(6))
    }

    fun icon(drawable: Int, label: Int, fill: Int = 0, action: () -> Unit) = ImageButton(svc).apply {
        setImageResource(drawable)
        contentDescription = ui.getString(label)
        setColorFilter(MojoPalette.PAPER)
        minimumWidth = touchSize
        minimumHeight = touchSize
        setPadding(dp(12), dp(12), dp(12), dp(12))
        backgroundTintList = null
        background = svc.mojoButton(fill)
        setOnClickListener { action() }
    }

    private fun composer(hintRes: Int, actionRes: Int, submit: (String) -> Unit): Pair<LinearLayout, EditText> {
        val field = EditText(svc).apply {
            hint = ui.getString(hintRes)
            setHintTextColor(MojoPalette.SECONDARY)
            setTextColor(MojoPalette.PAPER)
            typeface = MojoType.body
            textSize = MojoType.BODY
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
                EditorInfo.IME_FLAG_NO_FULLSCREEN
            minHeight = touchSize
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = mojoShape(d, MojoPalette.FIELD, 10f, MojoPalette.LINE)
        }
        val send = icon(R.drawable.ic_send, actionRes, MojoPalette.FILL) {
            val body = field.text.toString().trim()
            if (body.isNotEmpty() && field.isAttachedToWindow) submit(body)
        }
        field.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEND || id == EditorInfo.IME_ACTION_GO || id == EditorInfo.IME_ACTION_DONE) {
                send.performClick()
                true
            } else false
        }
        return row().apply {
            addView(field, flex(8))
            addView(send, LinearLayout.LayoutParams(touchSize, touchSize))
        } to field
    }

    /** In short landscape windows keep Stop, the editor and Send in one row above the IME. */
    private fun fitComposer(editor: LinearLayout, vararg headings: View, close: () -> Unit): (Int) -> Unit {
        val stop = if (svc.sessionOn) stopButton().also { editor.addView(it, 0) } else null
        val dismiss = icon(R.drawable.ic_close, R.string.overlay_close, action = close)
        editor.addView(dismiss)
        return { available ->
            val compact = available < dp(220)
            headings.forEach { it.visibility = if (compact) View.GONE else View.VISIBLE }
            stop?.visibility = if (compact) View.VISIBLE else View.GONE
            dismiss.visibility = if (compact) View.VISIBLE else View.GONE
        }
    }

    fun refreshAnswer() {
        val status = answerStatus ?: return
        val labels = ui
        val state = svc.overlay.state
        status.text = labels.getString(state.labelRes)
        answerMic?.contentDescription = labels.getString(svc.micActionLabel())
    }

    @SuppressLint("ClickableViewAccessibility")
    fun answer(text: String, anchor: Rect?, onFollowUp: (String) -> Unit) {
        if (kind == Kind.CONFIRM) return
        if (kind == Kind.COMMAND) {
            svc.overlay.agentText(text)
            return
        }
        val strings = ui
        val box = sheet(R.string.overlay_answer, 0.62f)
        val height = svc.screen.size().second
        val top = anchor == null || anchor.centerY() > height / 2
        val params = params(R.string.overlay_answer, top)
        val header = row()
        if (svc.sessionOn) header.addView(stopButton())
        header.addView(button(R.string.btn_copy, MojoPalette.SHEET) {
            svc.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                ClipData.newPlainText(strings.getString(R.string.app_name), text),
            )
            Toast.makeText(svc, strings.getString(R.string.toast_copied), Toast.LENGTH_SHORT).show()
        }, flex())
        header.addView(button(R.string.btn_speak, MojoPalette.SHEET) { svc.voice.say(text, force = true) }, flex())
        header.addView(icon(R.drawable.ic_close, R.string.overlay_close) { hideAnswer() })

        // A drag changes only the vertical offset and keeps the header within reach.
        fun offsets(): IntRange {
            val start = if (top) area.top else area.bottom
            return start..(start + (area.available - box.height).coerceAtLeast(0))
        }
        val handle = LinearLayout(svc).apply {
            gravity = Gravity.CENTER
            minimumHeight = touchSize
            contentDescription = strings.getString(R.string.overlay_move)
            isFocusable = true
            setOnClickListener {
                val range = offsets()
                params.y = if (params.y > (range.first + range.last) / 2) range.first else range.last
                overlayWindow("move answer") { wm.updateViewLayout(box, params) }
            }
            addView(View(svc).apply { background = mojoShape(d, MojoPalette.SECONDARY, 2f) },
                LinearLayout.LayoutParams(dp(40), dp(4)))
        }
        val status = if (svc.sessionOn) textLabel("", MojoType.DETAIL).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            handle.addView(this, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        } else null
        var downY = 0f
        var startY = 0
        var moved = false
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = event.rawY; startY = params.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val delta = (event.rawY - downY) * (if (top) 1 else -1)
                    if (moved || kotlin.math.abs(delta) >= dp(6)) {
                        moved = true
                        params.y = (startY + delta).toInt().coerceIn(offsets())
                        overlayWindow("move answer") { wm.updateViewLayout(box, params) }
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) view.performClick()
            }
            true
        }
        box.addView(handle, full())
        box.addView(header, full())
        val body = ScrollView(svc).apply {
            addView(textLabel(text, MojoType.BODY).apply {
                setTextColor(MojoPalette.PAPER)
                setLineSpacing(dp(3).toFloat(), 1f)
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                textAlignment = View.TEXT_ALIGNMENT_TEXT_START
                setPadding(dp(2), dp(8), dp(2), dp(8))
            })
        }
        box.addView(body, LinearLayout.LayoutParams(-1, -2, 1f))
        val follow = composer(R.string.hint_follow_up, R.string.btn_send) {
            if (panel === box && hideAnswer()) onFollowUp(it)
        }
        val mic = if (svc.sessionOn && svc.prefs.micMode != "type") {
            icon(R.drawable.ic_mic, svc.micActionLabel()) {
                if (panel === box && svc.sessionOn && hideAnswer()) svc.agent.pillTapped()
            }.also { follow.first.addView(it, 0) }
        } else null
        box.addView(follow.first, full(8))
        val fit = fitComposer(follow.first, handle, header) { hideAnswer() }
        if (present(box, Kind.ANSWER, params, fit)) {
            answerMic = mic
            answerStatus = status
            refreshAnswer()
        }
    }

    fun command() {
        if (!svc.sessionOn || kind == Kind.CONFIRM || kind == Kind.COMMAND) return
        val strings = ui
        val box = sheet(R.string.overlay_type_modes, 0.82f)
        val header = row()
        header.addView(textLabel(strings.getString(R.string.overlay_mode), 17f, true), flex(8))
        header.addView(stopButton())
        header.addView(icon(R.drawable.ic_close, R.string.overlay_close) { hideCommand() })
        box.addView(header, full())

        val hasMic = svc.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val unavailable = WakeWord.unavailableReason(svc)
        fun mode(id: String, label: Int): Button {
            val selected = id == svc.prefs.micMode
            val enabled = id == "type" || (hasMic && (id != "wake" || unavailable == null))
            return button(label) {
                if (panel !== box || !svc.sessionOn) return@button
                svc.prefs.micMode = id
                hideCommand()
                svc.applySettings()
                if (id != "wake") svc.overlay.agentText(strings.getString(when (id) {
                    "smart" -> R.string.overlay_mode_smart
                    "live" -> R.string.overlay_mode_live
                    else -> R.string.overlay_mode_type
                }), 1600)
            }.apply {
                isEnabled = enabled
                isSelected = selected
                if (id == "wake") contentDescription = strings.getString(R.string.mojo_wake_label)
                if (selected) {
                    background = svc.mojoButton(MojoPalette.FIELD, stroke = MojoPalette.PAPER)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_check, 0, 0, 0)
                    compoundDrawablePadding = dp(5)
                }
                if (!enabled) setTextColor(MojoPalette.SECONDARY)
            }
        }
        val choices = column().apply {
            addView(row().apply {
                addView(mode("smart", R.string.overlay_chip_smart), flex(8))
                addView(mode("wake", R.string.overlay_chip_wake), flex())
            }, full(10))
            addView(row().apply {
                addView(mode("live", R.string.overlay_chip_live), flex(8))
                addView(mode("type", R.string.overlay_chip_type), flex())
            }, full(8))
            if (unavailable != null) addView(textLabel(strings.getString(unavailable), MojoType.DETAIL), full(8))
            if (!hasMic) {
                addView(textLabel(strings.getString(R.string.voice_mic_missing), MojoType.DETAIL), full(8))
                addView(button(R.string.btn_open_app_settings) {
                    hideCommand()
                    svc.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${svc.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }, full(8))
            }
        }
        box.addView(ScrollView(svc).apply { addView(choices) }, LinearLayout.LayoutParams(-1, -2, 1f))
        val (row, input) = composer(R.string.hint_type_command, R.string.btn_run) {
            if (panel === box && svc.sessionOn && hideCommand()) svc.agent.handle(it)
        }
        box.addView(row, full(12))
        val params = params(R.string.overlay_type_modes).apply {
            softInputMode = softInputMode or LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        }
        // WindowManager.addView can return before the input connection exists. Ask once on
        // real window focus so an intentionally dismissed keyboard stays dismissed.
        input.requestFocus()
        input.viewTreeObserver.addOnWindowFocusChangeListener(object : ViewTreeObserver.OnWindowFocusChangeListener {
            override fun onWindowFocusChanged(hasFocus: Boolean) {
                if (!hasFocus) return
                input.viewTreeObserver.removeOnWindowFocusChangeListener(this)
                input.requestFocus()
                input.post {
                    if (panel !== box || !input.hasWindowFocus() || !input.isFocused) return@post
                    input.windowInsetsController?.show(WindowInsets.Type.ime())
                    svc.getSystemService(InputMethodManager::class.java).showSoftInput(input, 0)
                }
            }
        })
        present(box, Kind.COMMAND, params, fitComposer(row, header) { hideCommand() })
    }

    fun confirm(
        question: String,
        yes: String,
        no: String,
        target: String?,
        owner: Any,
        decide: (Boolean) -> Unit,
    ) {
        if (!svc.sessionOn) return
        val strings = ui
        val box = sheet(R.string.overlay_review, 0.85f)
        val header = row().apply {
            addView(textLabel(strings.getString(R.string.overlay_review), 17f, true).apply {
                isAccessibilityHeading = true
            }, flex(10))
            addView(stopButton())
        }
        box.addView(header, full())
        val body = column().apply {
            addView(textLabel(question, MojoType.SECTION, true).apply {
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                textAlignment = View.TEXT_ALIGNMENT_TEXT_START
            }, full(12))
            if (!target.isNullOrBlank()) {
                val bidi = BidiFormatter.getInstance(strings.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                addView(textLabel(strings.getString(R.string.overlay_target_fmt, bidi.unicodeWrap(target)), MojoType.BODY), full(8))
            }
            val hint = if (svc.prefs.provider != "skydive" && svc.agent.voiceReplyAllowed &&
                svc.agent.liveClient?.voiceApprovalAllowed != false)
                strings.getString(R.string.overlay_speech_fmt, yes, no) else strings.getString(R.string.overlay_expiry)
            addView(textLabel(hint, MojoType.DETAIL), full(8))
        }
        box.addView(ScrollView(svc).apply { addView(body) }, LinearLayout.LayoutParams(-1, -2, 1f))
        fun submit(approved: Boolean) {
            if (panel === box && svc.sessionOn) approval.answer(owner, approved)
        }
        val actions = row()
        actions.addView(button(R.string.btn_cancel) { submit(false) }, flex(10))
        actions.addView(button(R.string.state_confirm, MojoPalette.PAPER) { submit(true) }.apply {
            setTextColor(MojoPalette.CANVAS)
            filterTouchesWhenObscured = true
        }, flex())
        box.addView(actions, full(16))
        val params = params(R.string.overlay_review).apply { flags = flags or LayoutParams.FLAG_NOT_FOCUSABLE }
        if (present(box, Kind.CONFIRM, params)) {
            approval.show(owner) { approved ->
                remove(Kind.CONFIRM)
                decide(approved)
            }
        } else decide(false)
    }
}
