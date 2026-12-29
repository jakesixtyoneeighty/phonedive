package app.phonedive

import android.app.Activity
import android.graphics.Typeface
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.core.view.doOnLayout
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One row in a [showChoices] menu. */
class Choice(
    val title: String,
    val detail: String = "",
    val icon: Int = 0,
    val selected: Boolean = false,
    val enabled: Boolean = true,
    val pick: () -> Unit,
)

fun Activity.iconView(res: Int, tint: Int) = ImageView(this).apply {
    setImageResource(res)
    setColorFilter(tint)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/**
 * Hides an API key while the user types it, but does not declare a password field to the keyboard.
 * vivo replaces the keyboard for password fields with its own protected one, and that one also blocks
 * every screenshot. Accessibility still reports the field as a password.
 */
fun EditText.maskSecret() {
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    transformationMethod = PasswordTransformationMethod.getInstance()
}

private fun Activity.pickerText(label: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
    text = label
    textAlignment = View.TEXT_ALIGNMENT_VIEW_START // Latin provider names still align with Arabic labels.
    textSize = size
    setTextColor(color)
    setTypeface(MojoType.body, if (bold) Typeface.BOLD else Typeface.NORMAL)
}

/** One TalkBack target, including both the name and explanation. Never truncate a model name. */
private fun Activity.pickerRow(
    choice: Choice,
    opensPage: Boolean = false,
    beforePick: (() -> Unit)? = null,
) = object : LinearLayout(this) {
    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
}.apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    minimumHeight = dip(56)
    setPaddingRelative(dip(MojoSize.GAP), dip(10), dip(10), dip(10))
    isSelected = choice.selected
    isScreenReaderFocusable = true
    isFocusable = true
    isEnabled = choice.enabled
    background = if (choice.selected) {
        mojoButton(MojoPalette.FIELD, stroke = MojoPalette.SIGNAL)
    } else mojoButton(MojoPalette.SHEET)
    if (choice.icon != 0) {
        addView(iconView(choice.icon, if (choice.enabled) MojoPalette.PAPER else MojoPalette.SECONDARY),
            LinearLayout.LayoutParams(dip(22), dip(22)).apply { marginEnd = dip(14) })
    }
    val texts = LinearLayout(this@pickerRow).apply {
        orientation = LinearLayout.VERTICAL
        addView(pickerText(choice.title, MojoType.BODY, if (choice.enabled) MojoPalette.PAPER else MojoPalette.SECONDARY, choice.selected))
        if (choice.detail.isNotBlank()) {
            addView(pickerText(choice.detail, MojoType.DETAIL, MojoPalette.SECONDARY),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dip(3) })
        }
    }
    addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
    if (choice.selected) {
        addView(iconView(R.drawable.ic_check, MojoPalette.PAPER),
            LinearLayout.LayoutParams(dip(24), dip(24)).apply { marginStart = dip(8) })
    }
    if (opensPage) {
        addView(iconView(R.drawable.ic_expand, MojoPalette.SECONDARY).apply {
            rotation = if (window.decorView.layoutDirection == View.LAYOUT_DIRECTION_RTL) 90f else -90f
        }, LinearLayout.LayoutParams(dip(24), dip(24)).apply { marginStart = dip(4) })
    }
    if (choice.enabled) setOnClickListener {
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        beforePick?.invoke()
        choice.pick()
    }
}

private fun Activity.pickerButton(label: String, onClick: () -> Unit) = Button(this).apply {
    text = label
    textSize = MojoType.BODY
    isAllCaps = false
    typeface = MojoType.strong
    setTextColor(MojoPalette.PAPER)
    backgroundTintList = null
    stateListAnimator = null
    elevation = 0f
    textAlignment = View.TEXT_ALIGNMENT_CENTER
    gravity = Gravity.CENTER
    minHeight = dip(MojoSize.TARGET)
    minWidth = dip(MojoSize.TARGET)
    background = mojoButton(MojoPalette.FILL)
    setPadding(dip(14), dip(8), dip(14), dip(8))
    isFocusable = true
    setOnClickListener { onClick() }
}

/** The header stays in reach even when long descriptions or the keyboard shrink the list. */
private class PickerSheet(private val activity: Activity, direction: Int = activity.window.decorView.layoutDirection) {
    val dialog = BottomSheetDialog(activity)
    val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = NestedScrollView(activity).apply { addView(body) }
    private val title = activity.pickerText("", MojoType.SECTION, MojoPalette.PAPER).apply {
        typeface = MojoType.headline
        isAccessibilityHeading = true
    }
    private var previous: (() -> Unit)? = null
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { previous?.invoke() }
    }
    private val navigate = ImageButton(activity).apply {
        setColorFilter(MojoPalette.PAPER)
        backgroundTintList = null
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        isFocusable = true
        setPadding(activity.dip(10), activity.dip(10), activity.dip(10), activity.dip(10))
        background = activity.mojoButton(MojoPalette.SHEET)
        setOnClickListener { previous?.invoke() ?: dialog.dismiss() }
    }
    private val stop = activity.pickerButton(activity.getString(R.string.notif_action_end)) {
        AgentService.instance?.endSession("picker")
        dialog.dismiss()
    }.apply {
        contentDescription = activity.getString(R.string.btn_stop_session)
        minWidth = activity.dip(72)
    }
    private val panel = object : LinearLayout(activity) {
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus) refreshStop()
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = direction
        val gap = activity.dip(MojoSize.GAP)
        setPadding(gap, gap, gap, gap)
        addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(navigate, LinearLayout.LayoutParams(activity.dip(MojoSize.TARGET), activity.dip(MojoSize.TARGET)))
            addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = activity.dip(4)
                marginEnd = activity.dip(8)
            })
            addView(stop)
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dip(10) })
        addView(View(activity).apply { setBackgroundColor(MojoPalette.LINE) }, LinearLayout.LayoutParams(-1, activity.dip(1)))
        addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f).apply { topMargin = activity.dip(8) })
        setOnApplyWindowInsetsListener { view, insets ->
            // Material adds system bar padding to the parent. Reserve only the remaining IME area here.
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom
            val extra = (maxOf(bars.bottom, keyboard) - (view.parent as View).paddingBottom).coerceAtLeast(0)
            view.setPadding(gap, gap, gap, gap + extra)
            insets
        }
    }

    fun show() {
        // Keep a draft, but don't let its editor reopen the IME behind a second picker.
        (activity.currentFocus as? EditText)?.let {
            it.clearFocus()
            activity.window.insetsController?.hide(WindowInsets.Type.ime())
        }
        dialog.setProtections(emptyList())
        dialog.setContentView(panel)
        // Material installs its own surface at first layout.
        (panel.parent as View).doOnLayout { container ->
            container.backgroundTintList = null
            container.background = mojoShape(container.resources.displayMetrics.density, MojoPalette.SHEET).apply {
                val r = activity.dip(18).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN,
        )
        dialog.behavior.apply {
            val window = activity.windowManager.currentWindowMetrics
            val top = window.windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).top
            maxHeight = window.bounds.height() - top - activity.dip(MojoSize.GAP)
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }
        dialog.show()
        dialog.onBackPressedDispatcher.addCallback(dialog, back)
    }

    fun page(heading: String, onBack: (() -> Unit)? = null) {
        if (dialog.isShowing) dialog.window?.insetsController?.hide(WindowInsets.Type.ime())
        body.removeAllViews()
        scroll.scrollTo(0, 0)
        title.text = heading
        panel.accessibilityPaneTitle = heading
        previous = onBack
        back.isEnabled = onBack != null
        val rtl = panel.layoutDirection == View.LAYOUT_DIRECTION_RTL
        navigate.contentDescription = activity.getString(if (onBack == null) R.string.picker_close else R.string.step_back)
        navigate.setImageResource(if (onBack == null) R.drawable.ic_close else R.drawable.ic_expand)
        navigate.rotation = if (onBack == null) 0f else if (rtl) -90f else 90f
        refreshStop()
    }

    fun choices(rows: List<Choice>, closeOnPick: Boolean = true) {
        for (choice in rows) {
            val row = activity.pickerRow(choice, beforePick = if (closeOnPick) dialog::dismiss else null)
            body.addView(row)
            if (choice.selected) row.doOnLayout {
                if (row.bottom > scroll.height) scroll.scrollTo(0, (row.top - scroll.height / 3).coerceAtLeast(0))
            }
        }
    }

    private fun refreshStop() {
        stop.visibility = if (AgentService.instance?.sessionOn == true) View.VISIBLE else View.GONE
    }
}

fun Activity.showChoices(anchor: View, choices: List<Choice>, heading: String = getString(R.string.picker_options)) {
    PickerSheet(this, anchor.layoutDirection).apply {
        page(heading)
        this.choices(choices)
        show()
    }
}

/** Browse providers without changing the active account until a model or setting is chosen. */
class ModelSheet(
    private val activity: Activity,
    private val prefs: Prefs,
    private val scope: CoroutineScope,
    private val chatGptAuth: ChatGptAuth,
    private val skydiveAuth: SkydiveAuth,
    private val onChanged: () -> Unit,
    private val onAllOpenRouterModels: () -> Unit,
    private val onMoreSettings: () -> Unit,
) {
    private val d = activity.resources.displayMetrics.density
    private fun str(id: Int, vararg args: Any) = activity.getString(id, *args)

    private val sheet = PickerSheet(activity)
    private val dialog get() = sheet.dialog
    private var shown = prefs.provider
    private var browsing = true
    private var busy = false
    private var error = ""

    fun show() {
        renderProviders()
        sheet.show()
    }

    private fun renderProviders() {
        browsing = true
        sheet.page(str(R.string.setup_step_ai))
        for (provider in Assistants.all) {
            val active = provider.id == prefs.provider
            val model = if (active && prefs.hasActiveCredentials) Assistants.currentName(prefs) else ""
            val choice = Choice(provider.title, model.takeUnless { it == provider.title }.orEmpty(), provider.icon, selected = active) {
                shown = provider.id
                error = ""
                renderDetail()
            }
            sheet.body.addView(activity.pickerRow(choice, opensPage = true))
        }
    }

    private fun renderDetail() {
        browsing = false
        val provider = Assistants.provider(shown)
        val connected = prefs.hasCredentialsFor(shown)
        sheet.page(provider.title, ::renderProviders)
        val body = sheet.body
        body.addView(activity.pickerText(str(ABOUT.getValue(provider.id)), MojoType.BODY, MojoPalette.PAPER), noteParams())
        if (provider.live) {
            body.addView(activity.pickerText(str(R.string.picker_live_disclosure), MojoType.DETAIL, MojoPalette.SECONDARY), noteParams())
        }
        if (error.isNotEmpty()) body.addView(activity.pickerText(error, MojoType.BODY, MojoPalette.ALERT).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, noteParams())
        if (connected) {
            addModels(body)
            addOptions(body)
        } else {
            addConnect(body)
        }
    }

    private fun noteParams() = LinearLayout.LayoutParams(-1, -2).apply {
        marginStart = activity.dip(MojoSize.GAP)
        marginEnd = activity.dip(MojoSize.GAP)
        topMargin = activity.dip(4)
        bottomMargin = activity.dip(10)
    }

    private fun addModels(body: LinearLayout) {
        if (shown == "skydive" && prefs.provider != "skydive") {
            body.addView(primary(str(R.string.sheet_use, "Skydive")) { choose("") })
            return
        }
        val current = if (shown == prefs.provider) Assistants.currentModel(prefs) else null
        if (shown == "openrouter") {
            val presets = listOf(
                OpenRouterPreset.FASTEST to R.string.openrouter_preset_fastest,
                OpenRouterPreset.BALANCED to R.string.openrouter_preset_balanced,
                OpenRouterPreset.CAREFUL to R.string.openrouter_preset_careful,
            )
            for ((preset, label) in presets) {
                body.addView(modelRow(str(label), Assistants.displayName("openrouter", preset.modelId), current == preset.modelId) {
                    if (prefs.openrouterBackupModel.isBlank()) prefs.openrouterBackupModel = preset.backupModelId
                    choose(preset.modelId)
                })
            }
            val saved = prefs.openrouterModel
            if (OpenRouterPreset.matching(saved) == null) {
                val info = prefs.openrouterModels.firstOrNull { it.id == saved }
                body.addView(modelRow(info?.name ?: Assistants.displayName("openrouter", saved), "", current == saved) { choose(saved) })
            }
            val browse = if (prefs.provider == shown) R.string.sheet_all_models else R.string.picker_switch_models
            body.addView(link(str(browse)) {
                Assistants.activate(prefs, "openrouter")
                AgentService.instance?.applySettings()
                onChanged()
                dialog.dismiss()
                onAllOpenRouterModels()
            })
            return
        }
        for (m in Assistants.models(prefs, shown)) {
            body.addView(modelRow(m.name, m.note, current == m.id) { choose(m.id) })
        }
    }

    private fun choose(model: String) {
        Assistants.select(prefs, shown, model)
        AgentService.instance?.applySettings()
        onChanged()
        dialog.dismiss()
    }

    private fun modelRow(name: String, note: String, selected: Boolean, onClick: () -> Unit) =
        activity.pickerRow(Choice(name, note, selected = selected, pick = onClick))

    private fun addOptions(body: LinearLayout) {
        body.addView(View(activity).apply { setBackgroundColor(MojoPalette.LINE) },
            LinearLayout.LayoutParams(-1, activity.dip(1)).apply { topMargin = activity.dip(8); bottomMargin = activity.dip(8) })
        reasoning()?.let { (value, choices) ->
            val label = str(R.string.label_reasoning)
            body.addView(activity.pickerRow(Choice(label, value) {
                sheet.page(label, ::renderDetail)
                sheet.choices(choices, closeOnPick = false)
            }, opensPage = true))
        }
        body.addView(moreSettings())
    }

    private fun moreSettings(): View {
        val label = if (prefs.provider == shown) str(R.string.sheet_more_settings)
            else str(R.string.picker_switch_settings, Assistants.provider(shown).title)
        return link(label) {
            if (prefs.provider != shown) {
                Assistants.activate(prefs, shown)
                AgentService.instance?.applySettings()
            }
            onChanged()
            dialog.dismiss()
            onMoreSettings()
        }
    }

    /** The current level and the menu for it, or null for a provider with no such setting. */
    private fun reasoning(): Pair<String, List<Choice>>? {
        fun menu(options: List<Pair<String, String>>, now: String, set: (String) -> Unit): Pair<String, List<Choice>> {
            val rows = options.map { (id, label) ->
                Choice(label, selected = id == now) {
                    set(id)
                    AgentService.instance?.applySettings()
                    onChanged()
                    renderDetail()
                }
            }
            return (options.firstOrNull { it.first == now }?.second ?: now) to rows
        }
        return when (shown) {
            "gemini_live" -> menu(
                listOf("MINIMAL" to str(R.string.live_minimal), "LOW" to str(R.string.live_low), "MEDIUM" to str(R.string.live_medium)),
                prefs.geminiLiveReasoning,
            ) { prefs.geminiLiveReasoning = it }
            "chatgpt" -> {
                val model = prefs.chatGptModel
                val efforts = prefs.chatGptModels.firstOrNull { it.id == model }?.efforts?.ifEmpty { null } ?: ChatGptModelInfo.STANDARD_EFFORTS
                menu(efforts.map { it to effortName(it) }, prefs.chatGptEffectiveEffort(model)) { prefs.setChatGptEffort(model, it) }
            }
            "claude" -> menu(listOf("low", "medium", "high").map { it to effortName(it) }, prefs.claudeEffort) { prefs.claudeEffort = it }
            "deepseek", "gemini_flash", "openrouter" -> menu(
                listOf("auto" to str(R.string.thinking_auto), "off" to str(R.string.thinking_off), "low" to str(R.string.thinking_low)),
                prefs.thinkingMode,
            ) { prefs.thinkingMode = it }
            else -> null
        }
    }

    private fun effortName(e: String) = when (e) {
        "xhigh" -> str(R.string.effort_xhigh)
        "high" -> str(R.string.effort_high)
        "medium" -> str(R.string.effort_medium)
        "low" -> str(R.string.effort_low)
        "minimal" -> str(R.string.effort_minimal)
        "none" -> str(R.string.effort_none)
        else -> e.replaceFirstChar { it.uppercase() }
    }

    private fun addConnect(body: LinearLayout) {
        when (shown) {
            "skydive" -> body.addView(signIn { skydiveAuth.signIn(activity) })
            "chatgpt" -> body.addView(signIn { chatGptAuth.signIn(activity) })
            "claude" -> body.addView(moreSettings())
            else -> addKeyField(body)
        }
    }

    /** Auth errors may contain a server response. Show the recovery action, never that response. */
    private fun authError(provider: String, cause: Exception): String {
        if (provider == "chatgpt" && prefs.chatGptSignedIn) return str(R.string.picker_refresh_models)
        return str(when (SessionFault.classify(provider, cause.message.orEmpty()).code) {
            60 -> R.string.fault_pd60_steps
            65 -> R.string.fault_pd65_steps
            else -> R.string.picker_sign_in_error
        })
    }

    private fun signIn(run: suspend () -> Unit) = primary(str(if (busy) R.string.sheet_opening else R.string.sheet_sign_in)) {
        if (busy) return@primary
        val target = shown
        busy = true
        error = ""
        renderDetail()
        scope.launch {
            try {
                run()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (shown == target) error = authError(target, failure)
            } finally {
                busy = false
            }
            onChanged()
            if (dialog.isShowing) {
                // A late response must not replace another provider's partially typed key.
                if (browsing) renderProviders()
                else if (shown == target || (shown in setOf("skydive", "chatgpt") && !prefs.hasCredentialsFor(shown))) renderDetail()
            }
        }
    }.apply { isEnabled = !busy }

    private fun addKeyField(body: LinearLayout) {
        val target = shown
        val hint = when (target) {
            "openai_realtime" -> R.string.hint_openai_key
            "openrouter" -> R.string.hint_openrouter_key
            "deepseek" -> R.string.hint_deepseek_key
            else -> R.string.hint_gemini_key
        }
        val field = EditText(activity).apply {
            id = View.generateViewId()
            isSingleLine = true
            textSize = MojoType.BODY
            minHeight = activity.dip(52)
            setTextColor(MojoPalette.PAPER)
            setPadding(activity.dip(14), activity.dip(MojoSize.GAP), activity.dip(14), activity.dip(MojoSize.GAP))
            background = mojoShape(d, MojoPalette.CANVAS, stroke = MojoPalette.SECONDARY)
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSaveEnabled = false
            maskSecret()
        }
        body.addView(activity.pickerText(str(hint), MojoType.BODY, MojoPalette.PAPER, true).apply { labelFor = field.id }, noteParams())
        body.addView(field, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dip(MojoSize.GAP) })
        val message = activity.pickerText(str(R.string.picker_save_error), MojoType.DETAIL, MojoPalette.ALERT).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        body.addView(message, noteParams())
        val save = primary(str(R.string.btn_save)) {
            val key = field.text.toString().trim()
            if (key.isEmpty() || shown != target) return@primary
            try {
                when (target) {
                    "openai_realtime" -> prefs.openaiKey = key
                    "openrouter" -> prefs.openrouterKey = key
                    "deepseek" -> prefs.deepseekKey = key
                    "gemini_live", "gemini_flash" -> prefs.geminiKey = key
                    else -> return@primary
                }
            } catch (_: Exception) {
                message.visibility = View.VISIBLE
                return@primary
            }
            field.text.clear()
            onChanged()
            renderDetail()
        }
        fun updateSave() {
            val ready = field.text.isNotBlank()
            if (save.isEnabled == ready) return
            save.isEnabled = ready
            save.background = activity.mojoButton(if (ready) MojoPalette.FILL else MojoPalette.FIELD)
            save.setTextColor(if (save.isEnabled) MojoPalette.PAPER else MojoPalette.SECONDARY)
        }
        field.doAfterTextChanged {
            message.visibility = View.GONE
            updateSave()
        }
        field.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else {
                if (save.isEnabled) save.performClick()
                true
            }
        }
        updateSave()
        body.addView(save)
    }

    private fun primary(label: String, onClick: () -> Unit) = activity.pickerButton(label, onClick).apply {
        layoutParams = LinearLayout.LayoutParams(-1, -2)
    }

    private fun link(label: String, onClick: () -> Unit) =
        activity.pickerRow(Choice(label, pick = onClick), opensPage = true)

    private companion object {
        val ABOUT = mapOf(
            "skydive" to R.string.about_skydive,
            "gemini_live" to R.string.about_gemini_live,
            "openai_realtime" to R.string.about_openai_realtime,
            "chatgpt" to R.string.about_chatgpt,
            "gemini_flash" to R.string.about_gemini_flash,
            "deepseek" to R.string.about_deepseek,
            "openrouter" to R.string.about_openrouter,
            "claude" to R.string.about_claude,
        )
    }
}
