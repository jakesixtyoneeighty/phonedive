package app.phonedive

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class MojoPaletteTest {
    @Test
    fun nativeWindowsAndCustomViewsUseTheSameColors() {
        val document = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(File("src/main/res/values/colors.xml"))
        val colors = document.getElementsByTagName("color")
        val xml = buildMap {
            for (i in 0 until colors.length) {
                val node = colors.item(i) as Element
                put(node.getAttribute("name"), node.textContent.removePrefix("#").toInt(16) or 0xff000000.toInt())
            }
        }
        assertEquals(mapOf(
            "mojo_canvas" to MojoPalette.CANVAS, "mojo_sheet" to MojoPalette.SHEET,
            "mojo_field" to MojoPalette.FIELD, "mojo_line" to MojoPalette.LINE,
            "mojo_paper" to MojoPalette.PAPER, "mojo_secondary" to MojoPalette.SECONDARY,
            "mojo_signal" to MojoPalette.SIGNAL, "mojo_fill" to MojoPalette.FILL, "mojo_alert" to MojoPalette.ALERT,
        ), xml)
    }

    @Test
    fun bodyTextButtonsAndSignalRingHaveSufficientContrast() {
        fun luminance(rgb: Int): Double {
            fun linear(shift: Int): Double {
                val c = ((rgb ushr shift) and 255) / 255.0
                return if (c <= .04045) c / 12.92 else ((c + .055) / 1.055).pow(2.4)
            }
            return .2126 * linear(16) + .7152 * linear(8) + .0722 * linear(0)
        }
        fun checkContrast(foreground: Int, background: Int, minimum: Double = 4.5) {
            val ratio = (luminance(foreground) + .05) / (luminance(background) + .05)
            assertTrue("${foreground.toUInt().toString(16)} on ${background.toUInt().toString(16)} = $ratio", ratio >= minimum)
        }
        with(MojoPalette) {
            for (surface in listOf(CANVAS, SHEET, FIELD, LINE)) {
                for (label in listOf(PAPER, SECONDARY, ALERT)) checkContrast(label, surface)
            }
            checkContrast(PAPER, FILL)
            checkContrast(SIGNAL, CANVAS, 3.0)
            checkContrast(SIGNAL, SHEET, 3.0)
        }
    }
}
