package app.phonedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class WakeAssetsTest {
    @Test fun packagedGraphsMatchVerifiedBytesAndNoOtherKeywordsAreBundled() {
        val dir = File("src/main/assets/wakeword")
        val expected = WakeModels.expectedHashes
        val bundled = dir.listFiles().orEmpty().filter { it.extension == "onnx" }
        assertEquals(expected.keys, bundled.map { it.name }.toSet())
        for (file in bundled) {
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toHexString()
            assertEquals(file.name, expected[file.name], digest)
        }
        assertTrue(WakeStream.THRESHOLD in 0.01f..1f)
    }
}
