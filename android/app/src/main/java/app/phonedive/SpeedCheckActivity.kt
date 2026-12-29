package app.phonedive

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil

/**
 * On-device local control & speed benchmark (inspired by Mobile Dive `SpeedCheck.swift`).
 * Touches ONLY its own views, makes zero network/AI calls, and reports real device latency,
 * scroll distance + 800ms post-release drift, carousel drag, bilingual typing accuracy, and frame capture speed.
 */
class SpeedCheckActivity : Activity() {
    private val uncaught = CoroutineExceptionHandler { _, e -> L.w(AgentService.TAG, "speedcheck error: ${e.message}") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + uncaught)

    private lateinit var stage: FrameLayout
    private lateinit var statusView: TextView
    private lateinit var reportView: TextView
    private lateinit var actions: LinearLayout
    private lateinit var reportScroll: ScrollView
    private lateinit var copyBtn: Button
    private val reportLines = mutableListOf<String>()

    private val d get() = resources.displayMetrics.density

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Strings.localizedContext(newBase, Prefs(newBase).appLanguage))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyMojoEdgeToEdge(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = resources.configuration.layoutDirection
            setBackgroundColor(MojoPalette.CANVAS)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            v.setPadding(bars.left + dip(MojoSize.GUTTER), bars.top + dip(MojoSize.GAP), bars.right + dip(MojoSize.GUTTER), bars.bottom + dip(16))
            insets
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply {
            text = getString(R.string.speedcheck_title)
            textSize = MojoType.SECTION
            typeface = MojoType.headline
            setTextColor(MojoPalette.PAPER)
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dip(8) })
        header.addView(action(R.string.action_done, primary = false).apply {
            setOnClickListener { finish() }
        })
        root.addView(header)

        statusView = TextView(this).apply {
            text = getString(R.string.speedcheck_ready)
            textSize = MojoType.BODY
            typeface = MojoType.body
            setTextColor(MojoPalette.SECONDARY)
            setPadding(0, dip(MojoSize.GAP), 0, dip(18))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(statusView)

        // Keep the usual 260dp test surface. In compact windows it gets the remaining space.
        stage = FrameLayout(this).apply {
            background = mojoShape(d, MojoPalette.SHEET, stroke = MojoPalette.LINE)
            visibility = View.GONE
        }
        val compact = resources.configuration.run { screenHeightDp < 560 || fontScale > 1.3f }
        root.addView(stage, if (compact) LinearLayout.LayoutParams(-1, 0, 1f) else LinearLayout.LayoutParams(-1, dip(260)))

        val runBtn = action(R.string.speedcheck_run, primary = true).apply {
            setOnClickListener { startBenchmark() }
        }
        copyBtn = action(R.string.help_copy, primary = false).apply {
            visibility = View.GONE
            setOnClickListener {
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                    ClipData.newPlainText(getString(R.string.speedcheck_title), reportView.text)
                )
                Toast.makeText(this@SpeedCheckActivity, R.string.toast_copied, Toast.LENGTH_SHORT).show()
            }
        }
        actions = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(runBtn, LinearLayout.LayoutParams(0, -2, 1f))
            addView(copyBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dip(10) })
        }
        root.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dip(14) })

        reportView = TextView(this).apply {
            textSize = MojoType.DETAIL
            typeface = Typeface.MONOSPACE
            textDirection = View.TEXT_DIRECTION_LTR
            setTextColor(MojoPalette.PAPER)
            setPadding(dip(14), dip(MojoSize.GAP), dip(14), dip(MojoSize.GAP))
        }
        reportScroll = ScrollView(this).apply {
            background = mojoShape(d, MojoPalette.SHEET, stroke = MojoPalette.LINE)
            visibility = View.GONE
            addView(reportView)
        }
        root.addView(reportScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun action(@StringRes label: Int, primary: Boolean) = Button(this).apply {
        setText(label)
        isAllCaps = false
        textSize = MojoType.BODY
        minWidth = dip(MojoSize.TARGET)
        minHeight = dip(MojoSize.TARGET)
        setTextColor(MojoPalette.PAPER)
        typeface = MojoType.strong
        setPadding(dip(MojoSize.GAP), dip(10), dip(MojoSize.GAP), dip(10))
        backgroundTintList = null
        background = if (primary) mojoButton(MojoPalette.FILL)
            else mojoButton(MojoPalette.SHEET, stroke = MojoPalette.LINE)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun record(line: String) {
        reportLines += line
        reportView.text = reportLines.joinToString("\n")
    }

    private fun spread(ms: List<Long>): String {
        if (ms.isEmpty()) return "none"
        val s = ms.sorted()
        val med = s[s.size / 2]
        val p95 = s[(ceil(0.95 * s.size).toInt() - 1).coerceIn(0, s.lastIndex)]
        return "median ${med}ms · p95 ${p95}ms · max ${s.last()}ms (n=${s.size})"
    }

    /** A layout change or loss of focus must not turn the benchmark into input on another screen. */
    private fun checkTarget(view: View) {
        val visible = Rect()
        check(hasWindowFocus() && view.getGlobalVisibleRect(visible) &&
            visible.width() == view.width && visible.height() == view.height) {
            getString(R.string.test_visible)
        }
    }

    private fun startBenchmark() {
        val svc = AgentService.instance
        if (svc == null) {
            Toast.makeText(this, R.string.toast_enable_controls_first, Toast.LENGTH_LONG).show()
            return
        }
        if (svc.sessionOn) {
            Toast.makeText(this, R.string.speedcheck_stop_first, Toast.LENGTH_SHORT).show()
            return
        }
        if (stage.visibility == View.VISIBLE) return
        actions.visibility = View.GONE
        reportScroll.visibility = View.GONE
        stage.visibility = View.VISIBLE
        reportLines.clear()
        record("${getString(R.string.app_name)} ${BuildConfig.VERSION_NAME} · Android API ${android.os.Build.VERSION.SDK_INT} · ${android.os.Build.MODEL}")
        scope.launch {
            try {
                runTaps(svc)
                runScrolls(svc)
                runCarousel(svc)
                runTyping(svc)
                runCapture(svc)
                statusView.text = getString(R.string.speedcheck_done)
            } catch (e: Exception) {
                record("error: ${e.message}")
                statusView.text = getString(R.string.speedcheck_error)
            } finally {
                stage.removeAllViews()
                stage.visibility = View.GONE
                actions.visibility = View.VISIBLE
                copyBtn.visibility = View.VISIBLE
                reportScroll.visibility = View.VISIBLE
                reportScroll.scrollTo(0, 0)
            }
        }
    }

    private suspend fun runTaps(svc: AgentService) {
        statusView.text = getString(R.string.speedcheck_taps)
        stage.removeAllViews()
        val hits = mutableListOf<Long>()
        val btn = action(R.string.test_target, primary = true).apply {
            setOnClickListener { hits += SystemClock.uptimeMillis() }
        }
        stage.addView(btn, FrameLayout.LayoutParams(dip(200), -2, Gravity.CENTER))
        delay(250)
        suspend fun tap(): Boolean {
            checkTarget(btn)
            val loc = IntArray(2).also { btn.getLocationOnScreen(it) }
            return svc.executor.testTap(loc[0] + btn.width / 2f, loc[1] + btn.height / 2f)
        }
        val landed = mutableListOf<Long>()
        var missed = 0
        for (i in 0 until 8) {
            hits.clear()
            val t0 = SystemClock.uptimeMillis()
            val ok = tap()
            val limit = SystemClock.uptimeMillis() + 500
            while (hits.isEmpty() && SystemClock.uptimeMillis() < limit) delay(5)
            val hitAt = hits.firstOrNull()
            if (ok && hitAt != null) {
                val ms = hitAt - t0
                landed += ms
                L.i(AgentService.TAG, "PD_METRIC test_tap_ms=$ms ok=1")
            } else {
                missed++
                L.i(AgentService.TAG, "PD_METRIC test_tap_ms=${SystemClock.uptimeMillis() - t0} ok=0")
            }
            delay(80)
        }
        record("tap: ${spread(landed)}, missed=$missed")

        hits.clear()
        val burstStart = SystemClock.uptimeMillis()
        repeat(8) { tap() }
        val burstMs = SystemClock.uptimeMillis() - burstStart
        delay(250)
        record("tapBurst: ${hits.size}/8 in ${burstMs}ms")
    }

    private suspend fun runScrolls(svc: AgentService) {
        statusView.text = getString(R.string.speedcheck_scrolls)
        stage.removeAllViews()
        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dip(MojoSize.GAP), dip(8), dip(MojoSize.GAP), dip(8)) }
        for (i in 1..220) {
            list.addView(TextView(this).apply {
                text = getString(R.string.speedcheck_row, i)
                textSize = MojoType.BODY
                setTextColor(MojoPalette.PAPER)
                setPadding(0, dip(6), 0, dip(6))
            })
        }
        scroll.addView(list)
        stage.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        delay(250)
        val loc = IntArray(2).also { scroll.getLocationOnScreen(it) }
        val cx = loc[0] + scroll.width / 2f
        val top = loc[1].toFloat()
        val h = scroll.height.toFloat()
        for ((name, frac) in listOf("Small" to 0.25f, "Medium" to 0.50f, "Large" to 0.78f)) {
            scroll.scrollTo(0, 1200)
            delay(150)
            val y1 = top + h * (0.5f + frac / 2f)
            val y2 = top + h * (0.5f - frac / 2f)
            val before = scroll.scrollY
            checkTarget(scroll)
            val t0 = SystemClock.uptimeMillis()
            svc.executor.testDrag(cx, y1, cx, y2, 160)
            val callMs = SystemClock.uptimeMillis() - t0
            delay(60)
            val atLift = scroll.scrollY
            delay(800)
            val settled = scroll.scrollY
            record("scroll$name: dispatch=${callMs}ms · moved=${abs(settled - before)}px · drift=${abs(settled - atLift)}px")
        }
    }

    private suspend fun runCarousel(svc: AgentService) {
        statusView.text = getString(R.string.speedcheck_carousel)
        stage.removeAllViews()
        val hScroll = HorizontalScrollView(this)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dip(MojoSize.GAP), dip(24), dip(MojoSize.GAP), dip(24)) }
        for (i in 1..30) {
            row.addView(TextView(this).apply {
                text = getString(R.string.speedcheck_card, i)
                textSize = MojoType.DETAIL
                setTextColor(MojoPalette.PAPER)
                typeface = MojoType.strong
                gravity = Gravity.CENTER
                background = mojoShape(d, MojoPalette.FIELD, stroke = MojoPalette.LINE)
            }, LinearLayout.LayoutParams(dip(110), dip(80)).apply { marginEnd = dip(10) })
        }
        hScroll.addView(row)
        stage.addView(hScroll, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        delay(250)
        val loc = IntArray(2).also { hScroll.getLocationOnScreen(it) }
        val cy = loc[1] + hScroll.height / 2f
        val rtl = hScroll.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val x1 = loc[0] + hScroll.width * (if (rtl) 0.20f else 0.80f)
        val x2 = loc[0] + hScroll.width * (if (rtl) 0.80f else 0.20f)
        val before = hScroll.scrollX
        checkTarget(hScroll)
        val t0 = SystemClock.uptimeMillis()
        svc.executor.testDrag(x1, cy, x2, cy, 160)
        val callMs = SystemClock.uptimeMillis() - t0
        delay(450)
        record("carousel: dispatch=${callMs}ms · moved=${abs(hScroll.scrollX - before)}px")
    }

    private suspend fun runTyping(svc: AgentService) {
        statusView.text = getString(R.string.speedcheck_typing)
        stage.removeAllViews()
        val field = EditText(this).apply {
            hint = getString(R.string.speedcheck_input)
            setTextColor(MojoPalette.PAPER)
            setHintTextColor(MojoPalette.SECONDARY)
            textSize = MojoType.BODY
            setPadding(dip(14), dip(MojoSize.GAP), dip(14), dip(MojoSize.GAP))
            background = mojoShape(d, MojoPalette.FIELD, stroke = MojoPalette.LINE)
        }
        stage.addView(field, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        field.requestFocus()
        delay(350)
        val sample = "Best pizza 24/7 مرحبا 123"
        val obs = svc.screen.tree(forceFresh = true)
        checkTarget(field)
        val t0 = SystemClock.uptimeMillis()
        val out = svc.executor.run(Cmd("type", text = sample, raw = "type \"$sample\""), obs)
        val ms = SystemClock.uptimeMillis() - t0
        delay(200)
        val exact = field.text?.toString() == sample
        record("typing: ${ms}ms · exact=$exact · note=${out.note}")
    }

    private suspend fun runCapture(svc: AgentService) {
        statusView.text = getString(R.string.speedcheck_capture)
        val treeTimes = mutableListOf<Long>()
        val shotTimes = mutableListOf<Long>()
        repeat(5) {
            checkTarget(stage)
            val t0 = SystemClock.uptimeMillis()
            val obs = svc.screen.tree(forceFresh = true)
            treeTimes += SystemClock.uptimeMillis() - t0
            checkTarget(stage)
            val t1 = SystemClock.uptimeMillis()
            val img = svc.screen.captureClean(maxDim = 960, quality = 78, somFor = obs)
            if (img != null) shotTimes += SystemClock.uptimeMillis() - t1
            delay(80)
        }
        record("tree: ${spread(treeTimes)}")
        record("capture960: ${spread(shotTimes)}")
    }
}
