package app.phonedive

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.WindowInsetsController
import kotlin.math.roundToInt

/** Fixed ink and paper, even on devices that generate a palette from the wallpaper. */
object MojoPalette {
    const val CANVAS = 0xFF0D0D0D.toInt()
    const val SHEET = 0xFF191919.toInt()
    const val FIELD = 0xFF242424.toInt()
    const val LINE = 0xFF353535.toInt()
    const val PAPER = 0xFFF5F4F1.toInt()
    const val SECONDARY = 0xFFBDBDBD.toInt()
    const val SIGNAL = 0xFFD50D13.toInt() // ink and large graphics
    const val FILL = 0xFFAC0C11.toInt() // under paper labels
    const val ALERT = 0xFFFF777A.toInt() // small emphasis on dark surfaces
}

object MojoType {
    val headline: Typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    val body: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val strong: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    const val TITLE = 30f
    const val SECTION = 20f
    const val BODY = 16f
    const val DETAIL = 14f
}

object MojoSize {
    const val GUTTER = 20
    const val TARGET = 48
    const val RADIUS = 12f
    const val GAP = 12
}

internal fun Context.dip(size: Int) = (size * resources.displayMetrics.density).roundToInt()

fun mojoShape(d: Float, fill: Int, radius: Float = MojoSize.RADIUS, stroke: Int = 0) = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = d * radius
    if (stroke != 0) setStroke(d.roundToInt().coerceAtLeast(1), stroke)
}

internal fun Context.mojoButton(fill: Int, radius: Float = MojoSize.RADIUS, stroke: Int = 0): RippleDrawable {
    val density = resources.displayMetrics.density
    return RippleDrawable(ColorStateList.valueOf(0x35FFFFFF), mojoShape(density, fill, radius, stroke),
        mojoShape(density, Color.WHITE, radius))
}

@Suppress("DEPRECATION")
fun applyMojoEdgeToEdge(activity: Activity) {
    val window = activity.window
    val decor = window.decorView
    if (Build.VERSION.SDK_INT < 35) {
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
    }
    window.isNavigationBarContrastEnforced = false
    decor.post {
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(0, light)
    }
}
