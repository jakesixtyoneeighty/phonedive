package app.phonedive

import android.app.Activity
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged

/** The live surface owns only view state. Provider/session decisions stay with MainActivity. */
internal class MojoHome(
    private val activity: Activity,
    onMic: () -> Unit,
    onProvider: () -> Unit,
    onMode: (View) -> Unit,
    onExamples: (View) -> Unit,
    onSafety: () -> Unit,
    onSend: (String) -> Boolean,
) : LinearLayout(activity) {
    private fun px(value: Int) = context.dip(value)
    private fun str(id: Int) = context.getString(id)
    private val provider = Selector(activity).apply { setOnClickListener { onProvider() } }
    private val mode = Selector(activity).apply { setOnClickListener { onMode(this) } }
    private val choices = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(provider, LayoutParams(0, -2, 1f))
        addView(View(activity).apply { setBackgroundColor(MojoPalette.LINE) }, LayoutParams(px(1), px(22)))
        addView(mode, LayoutParams(0, -2, 1f))
    }
    private val warning = TextView(activity).apply {
        text = str(R.string.mojo_approval_off)
        typeface = MojoType.strong
        textSize = MojoType.DETAIL
        setTextColor(MojoPalette.ALERT)
        minHeight = px(48)
        gravity = Gravity.CENTER
        setOnClickListener { onSafety() }
    }
    private val mic = MojoMicView(activity).apply {
        isFocusable = true
        minimumHeight = px(48)
        minimumWidth = px(48)
        setOnClickListener { onMic() }
    }
    private val status = TextView(activity).apply {
        textSize = MojoType.TITLE
        typeface = MojoType.headline
        setTextColor(MojoPalette.PAPER)
        gravity = Gravity.CENTER
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, px(14), 0, 0)
    }
    private val detail = TextView(activity).apply {
        textSize = MojoType.BODY
        typeface = MojoType.body
        gravity = Gravity.CENTER
        setTextColor(MojoPalette.SECONDARY)
        setPadding(0, px(4), 0, 0)
    }
    val fault = LinearLayout(activity).apply {
        orientation = VERTICAL
        visibility = GONE
    }
    private val caption = LinearLayout(activity).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        addView(status, LayoutParams(-1, -2))
        addView(detail, LayoutParams(-1, -2))
    }
    private val center = LinearLayout(activity).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        addView(mic, LayoutParams(-1, px(230)))
        addView(caption, LayoutParams(-1, -2))
        addView(fault, LayoutParams(-1, -2))
    }
    private val stage = object : ScrollView(activity) {
        init {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(center)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = MeasureSpec.getSize(heightMeasureSpec)
            // Measure against the *viewport*. ScrollView offers its child unbounded height when
            // the IME opens, so measuring the art in the child would clip the ring and status.
            if (h > 0 && w > 0 && fault.visibility != VISIBLE) {
                caption.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                val diameter = minOf((w * .72f).toInt(), px(268), h - caption.measuredHeight - px(8))
                    .coerceAtLeast(px(MojoSize.TARGET))
                if (mic.layoutParams.height != diameter) {
                    mic.layoutParams.height = diameter
                    mic.requestLayout()
                }
                val bias = (h - caption.measuredHeight - diameter).coerceIn(0, px(300)) / 3
                if (center.paddingTop != bias) center.setPadding(0, bias, 0, 0)
            } else if (center.paddingTop != 0) {
                center.setPadding(0, 0, 0, 0)
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
    private val privacy = TextView(activity).apply {
        textSize = MojoType.DETAIL
        typeface = MojoType.body
        gravity = Gravity.CENTER
        setTextColor(MojoPalette.SECONDARY)
        setPadding(0, px(8), 0, px(12))
    }
    private val input = EditText(activity).apply {
        id = R.id.mojo_composer
        hint = str(R.string.hint_quick_command)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        setTextColor(MojoPalette.PAPER)
        setHintTextColor(MojoPalette.SECONDARY)
        textSize = 17f
        typeface = MojoType.body
        background = null
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        minHeight = px(48)
        setPaddingRelative(px(6), px(4), px(6), px(4))
    }
    private val send = activity.iconView(R.drawable.ic_send, MojoPalette.PAPER).apply {
        contentDescription = str(R.string.btn_run)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setPadding(px(10), px(10), px(10), px(10))
        setOnClickListener {
            val text = input.text.toString().trim()
            if (text.isNotEmpty() && onSend(text)) {
                input.text.clear()
                hideKeyboard()
            }
        }
    }
    private val examples = activity.iconView(R.drawable.mojo_examples, MojoPalette.SECONDARY).apply {
        contentDescription = str(R.string.mojo_examples)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setPadding(px(13), px(13), px(13), px(13))
        background = activity.mojoButton(MojoPalette.SHEET)
        setOnClickListener { onExamples(this) }
    }
    private val composer = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(px(6), px(7), px(7), px(7))
        background = mojoShape(resources.displayMetrics.density, MojoPalette.SHEET, 18f, MojoPalette.LINE)
        addView(examples, LayoutParams(px(48), px(48)))
        addView(input, LayoutParams(0, -2, 1f))
        addView(send, LayoutParams(px(48), px(48)))
    }
    private var config = ""
    private var reviewing = false

    fun approvalSpace(height: Int, bottomInset: Int) {
        val visible = height > 0
        if (visible != reviewing) {
            reviewing = visible
            if (visible) hideKeyboard()
            composer.visibility = if (visible) GONE else VISIBLE
            mic.isClickable = !visible
            mic.isFocusable = !visible
            mic.importantForAccessibility = if (visible) IMPORTANT_FOR_ACCESSIBILITY_NO else IMPORTANT_FOR_ACCESSIBILITY_YES
            mic.reviewing = visible
            lastStatus = ""
            requestLayout()
        }
        val clearance = (height - bottomInset).coerceAtLeast(0) + px(12)
        if (paddingBottom != clearance) setPadding(paddingLeft, 0, paddingRight, clearance)
    }

    private var lastStatus = ""
    private var lastDetail: String? = null

    init {
        orientation = VERTICAL
        setPadding(px(MojoSize.GUTTER), 0, px(MojoSize.GUTTER), px(12))
        addView(choices, LayoutParams(-1, -2))
        addView(warning, LayoutParams(-1, -2))
        addView(stage, LayoutParams(-1, 0, 1f))
        addView(privacy, LayoutParams(-1, -2))
        addView(composer, LayoutParams(-1, -2))
        input.doAfterTextChanged { renderSend() }
        input.setOnEditorActionListener { _, action, _ ->
            if (action in setOf(EditorInfo.IME_ACTION_SEND, EditorInfo.IME_ACTION_DONE, EditorInfo.IME_ACTION_GO)) {
                if (send.isEnabled) send.performClick()
                true
            } else false
        }
        renderSend()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = MeasureSpec.getSize(heightMeasureSpec) - paddingBottom
        choices.visibility = if (reviewing || height < px(288)) GONE else VISIBLE
        privacy.visibility = if (reviewing || height < px(503)) GONE else VISIBLE
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun renderSend() {
        val ready = input.text.isNotBlank()
        send.isEnabled = ready
        send.background = context.mojoButton(if (ready) MojoPalette.FILL else MojoPalette.LINE, radius = 14f)
        send.setColorFilter(if (ready) MojoPalette.PAPER else MojoPalette.SECONDARY)
    }

    fun reviewRetry(draft: String?) = compose(draft?.takeIf { input.text.isEmpty() })

    fun compose(example: String? = null) {
        if (example != null) {
            input.setText(example)
            input.setSelection(input.length())
        }
        input.requestFocus()
        input.post { windowInsetsController?.show(WindowInsets.Type.ime()) }
    }

    fun hideKeyboard() {
        input.clearFocus()
        windowInsetsController?.hide(WindowInsets.Type.ime())
    }

    fun configure(prefs: Prefs, modeLabel: Int, modeIcon: Int) {
        val choice = Assistants.provider(prefs.provider)
        provider.bind(choice.title, choice.icon, R.string.mojo_provider_fmt)
        mode.bind(str(modeLabel), modeIcon, R.string.mojo_mode_fmt)
        config = prefs.micMode
        warning.visibility = if (prefs.yoloMode) VISIBLE else GONE
        privacy.text = context.getString(R.string.privacy_short_fmt, choice.title)
        lastStatus = ""
    }

    /** Level-only callbacks update the canvas, leaving text, focus and the editable draft untouched. */
    fun render(active: Boolean, state: AgentState, action: String?, rms: Float, wakeProblem: Int?, voiceProblem: Int?) {
        val phase = if (reviewing) AgentState.WAITING else if (active) state else AgentState.IDLE
        mic.render(phase, rms)
        val signature = "$active/$phase/$config/$wakeProblem/$voiceProblem/${fault.visibility}"
        if (signature == lastStatus && action == lastDetail) return
        lastStatus = signature
        lastDetail = action
        val faultShown = fault.visibility == VISIBLE
        mic.visibility = if (faultShown) GONE else VISIBLE
        caption.visibility = mic.visibility
        if (faultShown) return
        val typeOnly = config == "type" || voiceProblem == R.string.voice_recognizer_unavailable
        mic.typeOnly = typeOnly
        val main = when (phase) {
            AgentState.IDLE -> when {
                typeOnly -> R.string.mojo_type
                config == "wake" && !active && wakeProblem == null -> R.string.mojo_arm
                else -> R.string.mojo_talk
            }
            AgentState.WAKE -> R.string.mojo_armed
            AgentState.WAITING -> if (reviewing) R.string.mojo_review else R.string.mojo_wait_reply
            else -> phase.labelRes
        }
        val secondary = when {
            reviewing -> ""
            voiceProblem != null && phase == AgentState.IDLE -> str(voiceProblem)
            wakeProblem != null && phase == AgentState.IDLE -> str(wakeProblem)
            phase == AgentState.WAKE -> str(R.string.mojo_armed_detail)
            phase == AgentState.IDLE -> str(R.string.mojo_off)
            phase in setOf(AgentState.LISTENING, AgentState.HEARING, AgentState.FOLLOW_UP) -> str(R.string.mojo_input_live)
            else -> action.orEmpty()
        }
        status.text = str(main)
        // TalkBack should not speak the wake phrase into an armed microphone.
        status.contentDescription = if (phase == AgentState.WAKE) str(R.string.overlay_armed) else null
        detail.text = secondary
        detail.visibility = if (secondary.isBlank()) GONE else VISIBLE
        val error = (wakeProblem != null || voiceProblem != null) && phase == AgentState.IDLE
        detail.setTextColor(if (error) MojoPalette.ALERT else MojoPalette.SECONDARY)
        mic.contentDescription = str(when {
            phase == AgentState.WAKE -> R.string.mojo_talk_now
            phase == AgentState.IDLE && typeOnly -> R.string.mojo_type_action
            phase == AgentState.IDLE -> main
            phase == AgentState.RECORDING -> R.string.overlay_save
            else -> R.string.btn_stop_session
        })
    }

    private class Selector(activity: Activity) : LinearLayout(activity) {
        private val icon = activity.iconView(R.drawable.ic_mic, MojoPalette.PAPER)
        private val label = TextView(context).apply {
            setTextColor(MojoPalette.PAPER)
            textSize = 15f
            typeface = MojoType.strong
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        init {
            gravity = Gravity.CENTER
            isFocusable = true
            minimumHeight = context.dip(52)
            background = context.mojoButton(MojoPalette.CANVAS)
            addView(icon, LayoutParams(context.dip(20), context.dip(20)))
            addView(label, LayoutParams(-2, -2).apply {
                marginStart = context.dip(8)
                marginEnd = context.dip(4)
            })
            addView(activity.iconView(R.drawable.ic_expand, MojoPalette.SECONDARY),
                LayoutParams(context.dip(18), context.dip(18)))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val small = width < context.dip(170) || resources.configuration.fontScale >= 1.35f
            icon.visibility = if (small) GONE else VISIBLE
            label.maxWidth = (width - context.dip(if (small) 34 else 58)).coerceAtLeast(context.dip(42))
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        fun bind(text: String, image: Int, description: Int) {
            label.text = text
            icon.setImageResource(image)
            contentDescription = context.getString(description, text)
        }
    }
}
