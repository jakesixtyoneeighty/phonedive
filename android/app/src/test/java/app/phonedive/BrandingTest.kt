package app.phonedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.security.MessageDigest
import javax.xml.parsers.DocumentBuilderFactory

class BrandingTest {
    private val main = File("src/main")

    private fun labels(folder: String): Map<String, String> {
        val parser = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        return buildMap {
            for (file in main.resolve("res/$folder").listFiles().orEmpty().filter { it.extension == "xml" }) {
                val strings = parser.parse(file).getElementsByTagName("string")
                for (index in 0 until strings.length) {
                    val entry = strings.item(index) as Element
                    val key = entry.getAttribute("name")
                    check(put(key, entry.textContent) == null) { "Duplicate $folder/$key" }
                }
            }
        }
    }

    @Test
    fun wakeAndSetupInstructionsMatchTheActualControlsInBothLanguages() {
        for (folder in listOf("values", "values-ar")) {
            val text = labels(folder)
            assertEquals("Hey Mojo", text.getValue("app_name"))
            assertEquals("Hey Mojo", text.getValue("mic_wake"))
            assertEquals(text.getValue("mic_wake"), text.getValue("overlay_chip_wake"))
            for (key in listOf("mic_hint_wake", "mic_wake_about", "setup_help_body", "mojo_arm", "mojo_armed")) {
                assertTrue("$folder/$key", text.getValue(key).contains(text.getValue("mic_wake")))
            }
            for (key in listOf("setup_access_desc", "setup_block_steps", "fault_pd63_steps")) {
                assertTrue("$folder/$key", text.getValue(key).contains(text.getValue("service_name")))
            }
        }
    }

    @Test
    fun oldNameOnlyAppearsInAttribution() {
        val english = labels("values")
        val arabic = labels("values-ar")
        assertEquals(english.keys, arabic.keys)
        val oldApp = Regex("""Phone\s*Dive|فون\s*دايف""", RegexOption.IGNORE_CASE)
        val oldKeyword = Regex("""Jarvis|جار[فڤ]ي?س""", RegexOption.IGNORE_CASE)
        for (labels in listOf(english, arabic)) {
            assertTrue(oldApp.containsMatchIn(labels.getValue("mojo_origins")))
            for ((key, value) in labels) {
                assertFalse(key, oldKeyword.containsMatchIn(value))
                if (key !in setOf("mojo_origins", "mojo_upstream")) assertFalse(key, oldApp.containsMatchIn(value))
            }
        }
    }

    @Test
    fun keepsSharedPreprocessingWithoutRepackagingTheOldClassifier() {
        val assets = main.resolve("assets")
        assertTrue(assets.resolve("wakeword/melspectrogram.onnx").isFile)
        assertTrue(assets.resolve("wakeword/embedding_model.onnx").isFile)
        // The original classifier at 015b6994 must fail this test even if renamed.
        val oldClassifier = "94a13cfe60075b132f6a472e7e462e8123ee70861bc3fb58434a73712ee0d2cb"
        for (file in assets.walkTopDown().filter { it.isFile }) {
            assertFalse(file.name, file.name.contains("jarvis", ignoreCase = true))
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            assertNotEquals(file.name, oldClassifier, digest.joinToString("") { "%02x".format(it) })
        }
    }
}
