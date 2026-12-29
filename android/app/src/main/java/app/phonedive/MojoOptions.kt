package app.phonedive

import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView

/** Use equal-width segments only while each translated option fits at the chosen text size. */
internal class MojoOptions(context: Context) : LinearLayout(context) {
    init {
        val space = context.dip(4)
        setPadding(space, space, space, space)
        background = mojoShape(resources.displayMetrics.density, MojoPalette.FIELD)
        isBaselineAligned = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val stack = (0 until childCount).any {
            val label = getChildAt(it) as TextView
            (label.paint.measureText(label.text.toString()) + label.paddingLeft + label.paddingRight) * childCount > width
        }
        orientation = if (stack) VERTICAL else HORIZONTAL
        for (i in 0 until childCount) {
            (getChildAt(i).layoutParams as LayoutParams).apply {
                this.width = if (stack) LayoutParams.MATCH_PARENT else 0
                height = LayoutParams.WRAP_CONTENT
                weight = if (stack) 0f else 1f
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
