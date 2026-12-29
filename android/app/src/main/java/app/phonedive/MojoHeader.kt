package app.phonedive

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Stays outside the scrolling area, so ending a session never requires finding the top of Settings. */
internal class MojoHeader(
    activity: Activity,
    onSettings: (Boolean) -> Unit,
    onStop: () -> Unit,
) : LinearLayout(activity) {
    private val wordmark = ImageView(context).apply {
        setImageResource(R.drawable.mojo_wordmark)
        contentDescription = context.getString(R.string.app_name)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val title = TextView(context).apply {
        text = context.getString(R.string.action_settings)
        textSize = 24f
        typeface = MojoType.headline
        setTextColor(MojoPalette.PAPER)
        isAccessibilityHeading = true
    }
    private val spacer = View(context)
    private val stop = TextView(context).apply {
        text = context.getString(R.string.notif_action_end)
        contentDescription = context.getString(R.string.btn_stop_session)
        textSize = MojoType.BODY
        typeface = MojoType.strong
        gravity = Gravity.CENTER
        setTextColor(MojoPalette.PAPER)
        minimumHeight = context.dip(MojoSize.TARGET)
        minimumWidth = context.dip(72)
        background = context.mojoButton(MojoPalette.FILL)
        setPadding(context.dip(14), context.dip(6), context.dip(14), context.dip(6))
        setOnClickListener { onStop() }
    }
    private val settings = activity.iconView(R.drawable.ic_settings, MojoPalette.PAPER).apply {
        contentDescription = context.getString(R.string.action_settings)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        setPadding(context.dip(11), context.dip(11), context.dip(11), context.dip(11))
        background = context.mojoButton(MojoPalette.CANVAS, 24f)
        setOnClickListener { onSettings(true) }
    }
    private val done = TextView(context).apply {
        text = context.getString(R.string.action_done)
        textSize = MojoType.BODY
        typeface = MojoType.strong
        gravity = Gravity.CENTER
        setTextColor(MojoPalette.PAPER)
        background = context.mojoButton(MojoPalette.SHEET, stroke = MojoPalette.LINE)
        minimumWidth = context.dip(64)
        minHeight = context.dip(MojoSize.TARGET)
        setPadding(context.dip(12), 0, context.dip(12), 0)
        setOnClickListener { onSettings(false) }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(context.dip(MojoSize.GUTTER), context.dip(8), context.dip(16), context.dip(8))
        addView(wordmark, LayoutParams(context.dip(109), context.dip(57)))
        addView(title, LayoutParams(0, -2, 1f))
        addView(spacer, LayoutParams(0, 1, 1f))
        addView(stop, LayoutParams(-2, -2).apply { marginEnd = context.dip(10) })
        addView(settings, LayoutParams(context.dip(48), context.dip(48)))
        addView(done)
    }

    fun render(editing: Boolean, session: Boolean) {
        title.visibility = if (editing) VISIBLE else GONE
        done.visibility = title.visibility
        settings.visibility = if (editing) GONE else VISIBLE
        spacer.visibility = settings.visibility
        wordmark.visibility = settings.visibility
        stop.visibility = if (session) VISIBLE else GONE
    }
}
