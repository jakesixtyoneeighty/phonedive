package app.phonedive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Non-interactive annotations in physical screen coordinates. Controls live in separate accessible windows. */
internal class OverlayCanvas(context: Context) : View(context) {
    private data class BoxMark(val rect: RectF, val label: String?)
    private data class InkMark(val path: Path, val color: Int, val widthPx: Float)

    private fun dp(value: Float) = value * resources.displayMetrics.density
    private val positions = IntArray(2)
    private val marks = ArrayList<Triple<Float, Float, String?>>()
    private val boxes = ArrayList<BoxMark>()
    private val inks = ArrayList<InkMark>()
    private val ripples = ArrayList<Triple<Float, Float, Long>>()
    private val labels = ArrayList<Triple<Float, Float, String>>()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
        color = MojoPalette.PAPER
        textAlign = Paint.Align.CENTER
    }
    private val pointer = Path().apply {
        moveTo(0f, 0f)
        lineTo(dp(3f), dp(26f))
        lineTo(dp(9f), dp(20f))
        lineTo(dp(15f), dp(30f))
        lineTo(dp(20f), dp(27f))
        lineTo(dp(14f), dp(17f))
        lineTo(dp(23f), dp(16f))
        close()
    }
    private var cx = -1f
    private var cy = -1f
    private var travel: ValueAnimator? = null
    private val hidePointer = Runnable {
        cx = -1f
        invalidate()
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun reset() {
        travel?.cancel()
        removeCallbacks(hidePointer)
        hidePointer.run()
        ripples.clear()
        clearMarks()
    }

    fun flyTo(x: Float, y: Float, press: Boolean) {
        travel?.cancel()
        removeCallbacks(hidePointer)
        if (cx < 0 || !ValueAnimator.areAnimatorsEnabled()) {
            cx = x
            cy = y
            invalidate()
        } else {
            val sx = cx
            val sy = cy
            travel = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 140
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    cx = sx + (x - sx) * it.animatedFraction
                    cy = sy + (y - sy) * it.animatedFraction
                    invalidate()
                }
                start()
            }
        }
        if (press) ripple(x, y)
        postDelayed(hidePointer, 4500)
    }

    fun ripple(x: Float, y: Float) {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        ripples += Triple(x, y, SystemClock.uptimeMillis())
        invalidate()
    }

    fun mark(x: Float, y: Float, label: String?) {
        marks += Triple(x, y, label)
        invalidate()
    }

    fun box(rect: Rect, label: String?) {
        boxes += BoxMark(RectF(rect), label)
        invalidate()
    }

    fun arrow(x1: Float, y1: Float, x2: Float, y2: Float, label: String?) {
        val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
        val head = dp(16f)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
            for (a in listOf(angle - 0.5, angle + 0.5)) {
                moveTo(x2, y2)
                lineTo((x2 - head * cos(a)).toFloat(), (y2 - head * sin(a)).toFloat())
            }
        }
        inks += InkMark(path, MojoPalette.SIGNAL, dp(3.5f))
        if (!label.isNullOrBlank()) labels += Triple((x1 + x2) / 2, (y1 + y2) / 2 - dp(18f), label)
        invalidate()
    }

    fun ink(colorName: String, widthDp: Float, pts: FloatArray) {
        if (pts.size < 2) return
        val path = Path().apply {
            moveTo(pts[0], pts[1])
            for (i in 2 until pts.lastIndex step 2) lineTo(pts[i], pts[i + 1])
        }
        // These are drawing command colors requested by the user.
        val color = when (colorName.lowercase()) {
            "red" -> 0xFFFF383C.toInt()
            "orange" -> 0xFFFF8D28.toInt()
            "yellow", "gold" -> 0xFFFFCC00.toInt()
            "green" -> 0xFF34C759.toInt()
            "cyan", "sky" -> 0xFF00C0E8.toInt()
            "purple", "violet" -> 0xFFCB30E0.toInt()
            "pink" -> 0xFFFF2D55.toInt()
            "white" -> Color.WHITE
            "black", "ink" -> MojoPalette.CANVAS
            else -> 0xFF0088FF.toInt()
        }
        inks += InkMark(path, color, dp(widthDp))
        invalidate()
    }

    fun clearMarks() {
        marks.clear()
        boxes.clear()
        inks.clear()
        labels.clear()
        invalidate()
    }

    private inline fun outline(color: Int, thickness: Float, draw: (Paint) -> Unit) {
        stroke.color = if (Color.luminance(color) > 0.55f) MojoPalette.CANVAS else MojoPalette.PAPER
        stroke.strokeWidth = thickness + dp(3f)
        draw(stroke)
        stroke.color = color
        stroke.strokeWidth = thickness
        draw(stroke)
    }

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(positions)
        canvas.translate(-positions[0].toFloat(), -positions[1].toFloat())
        for (ink in inks) {
            outline(ink.color, ink.widthPx) { canvas.drawPath(ink.path, it) }
        }
        for ((x, y, label) in labels) caption(canvas, label, x, y)
        for ((rect, label) in boxes) {
            outline(MojoPalette.SIGNAL, dp(3f)) { canvas.drawRoundRect(rect, dp(8f), dp(8f), it) }
            caption(canvas, label, rect.centerX(), rect.top - dp(22f))
        }
        for ((x, y, label) in marks) {
            outline(MojoPalette.SIGNAL, dp(3.5f)) { canvas.drawCircle(x, y, dp(34f), it) }
            caption(canvas, label, x, y + dp(56f))
        }
        val now = SystemClock.uptimeMillis()
        ripples.removeAll { now - it.third >= 360 }
        for ((x, y, start) in ripples) {
            val t = (now - start) / 360f
            outline(MojoPalette.SIGNAL, dp(3f)) {
                it.alpha = (230 * (1 - t)).toInt()
                canvas.drawCircle(x, y, dp(10f + 32f * t), it)
            }
        }
        if (ripples.isNotEmpty()) postInvalidateOnAnimation()
        if (cx >= 0f) {
            canvas.save()
            canvas.translate(cx, cy)
            canvas.scale(if (cx + dp(30f) > width) -1f else 1f, if (cy + dp(36f) > height) -1f else 1f)
            outline(MojoPalette.PAPER, dp(2f)) { canvas.drawPath(pointer, it) }
            fill.color = MojoPalette.SIGNAL
            canvas.drawPath(pointer, fill)
            canvas.restore()
        }
    }

    private fun caption(canvas: Canvas, label: String?, x: Float, y: Float) {
        if (label.isNullOrBlank() || width <= dp(40f)) return
        val fitted = TextUtils.ellipsize(label, text, width - dp(40f), TextUtils.TruncateAt.END).toString()
        val halfWidth = (text.measureText(fitted) / 2 + dp(9f)).coerceAtMost(width / 2f)
        val halfHeight = ((text.descent() - text.ascent()) / 2 + dp(6f)).coerceAtMost(height / 2f)
        val centerX = x.coerceIn(halfWidth, width - halfWidth)
        val centerY = y.coerceIn(halfHeight, height - halfHeight)
        fill.color = MojoPalette.SHEET
        canvas.drawRoundRect(
            centerX - halfWidth, centerY - halfHeight, centerX + halfWidth, centerY + halfHeight,
            dp(8f), dp(8f), fill,
        )
        canvas.drawText(fitted, centerX, centerY - (text.ascent() + text.descent()) / 2, text)
    }
}
