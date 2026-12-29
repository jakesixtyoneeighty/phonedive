package app.phonedive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.Button
import androidx.core.content.ContextCompat
import kotlin.math.min

/** Shared by home and the floating control. Only the work segment is clock-driven. */
class MojoMicView(context: Context) : View(context) {
    private val ring = asset(R.drawable.mojo_ink)
    private val outline = asset(R.drawable.mojo_outline)
    private val track = asset(R.drawable.mojo_outline).apply { setTint(MojoPalette.LINE) }
    private val microphone = asset(R.drawable.mojo_mic)
    private val shield = asset(R.drawable.ic_shield).apply { setTint(MojoPalette.PAPER) }
    private val keyboard = asset(R.drawable.ic_keyboard).apply { setTint(MojoPalette.PAPER) }
    private val stopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MojoPalette.PAPER }
    private val segment = Path()
    private var state = AgentState.IDLE
    private var level = 0f
    private var angle = 0f
    private var motion: ValueAnimator? = null
    private var visibleToUser = false
    var reviewing = false
        set(value) {
            if (field != value) { field = value; invalidate() }
        }
    var typeOnly = false
        set(value) {
            if (field != value) { field = value; invalidate() }
        }

    private val working get() = state == AgentState.ARMING || state == AgentState.THINKING ||
        state == AgentState.ACTING || state == AgentState.FINISHING
    private val listening get() = state == AgentState.LISTENING || state == AgentState.HEARING || state == AgentState.FOLLOW_UP
    private fun asset(id: Int) = requireNotNull(ContextCompat.getDrawable(context, id)).mutate()

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        // There is no stateful background to redraw the mark on release during silence.
        invalidate()
    }

    fun render(state: AgentState, rms: Float) {
        if (this.state != state) {
            this.state = state
            level = 0f
            syncMotion()
            invalidate()
        }
        if (!listening) return
        // Envelope follower with a fast attack and a softer decay. Silence produces no motion.
        val sample = if (rms.isFinite() && ValueAnimator.areAnimatorsEnabled()) rms.coerceIn(0f, 10f) / 10f else 0f
        val next = if (sample > level) sample else (level * .54f + sample * .46f).takeIf { it > .005f } ?: 0f
        if (level != next) { level = next; postInvalidateOnAnimation() }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visibleToUser = isVisible
        syncMotion()
    }

    override fun onDetachedFromWindow() {
        visibleToUser = false
        syncMotion()
        super.onDetachedFromWindow()
    }

    private fun syncMotion() {
        if (!working || !visibleToUser || !ValueAnimator.areAnimatorsEnabled()) {
            motion?.cancel()
            motion = null
            angle = 0f
            return
        }
        if (motion == null) motion = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                if (!ValueAnimator.areAnimatorsEnabled()) syncMotion()
                else angle = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val side = min(w, h)
        fun center(drawable: Drawable, fraction: Float) {
            val r = (side * fraction / 2).toInt()
            drawable.setBounds(w / 2 - r, h / 2 - r, w / 2 + r, h / 2 + r)
        }
        center(outline, 1f)
        center(ring, 1f)
        center(track, 1f)
        center(microphone, if (side < context.dip(80)) .80f else .60f)
        center(keyboard, .45f)
        center(shield, .47f)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy)
        val pressed = if (isPressed && ValueAnimator.areAnimatorsEnabled()) .96f else 1f
        canvas.save()
        canvas.scale(pressed, pressed, cx, cy)
        when {
            working -> {
                track.draw(canvas)
                segment.rewind()
                segment.moveTo(cx, cy)
                segment.arcTo(cx - r, cy - r, cx + r, cy + r, angle - 90f, 115f, false)
                segment.close()
                canvas.save()
                canvas.clipPath(segment)
                ring.draw(canvas)
                canvas.restore()
            }
            listening -> {
                val scale = .90f + .17f * level
                canvas.save()
                canvas.scale(scale, scale, cx, cy)
                ring.draw(canvas)
                canvas.restore()
            }
            state == AgentState.WAITING || state == AgentState.RECORDING || state == AgentState.WAKE -> ring.draw(canvas)
            else -> outline.draw(canvas)
        }
        when {
            working -> canvas.drawRoundRect(cx - .21f*r, cy - .21f*r, cx + .21f*r, cy + .21f*r, .03f*r, .03f*r, stopPaint)
            reviewing -> shield.draw(canvas)
            typeOnly && !listening -> keyboard.draw(canvas)
            else -> microphone.draw(canvas)
        }
        canvas.restore()
    }
}
