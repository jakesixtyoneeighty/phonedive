package app.phonedive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class WakeStreamTest {
    private val voice = ShortArray(1280) { 90 }
    private val silence = ShortArray(1280)

    @Test fun persistentRecognizerErrorsCannotReopenTheMicIndefinitely() {
        val attempts = RecognitionAttempts()
        assertTrue(attempts.retry())
        assertTrue(attempts.retry())
        repeat(15) { assertFalse(attempts.retry()) }
        attempts.reset()
        assertTrue(attempts.retry())
    }

    /** Instrument the real rolling windows without loading Android native libraries on the JVM. */
    private class Features(var probability: Float = 1f) : WakeFeatures {
        override var silence: WakeStream.Silence? = null
        var step = 0
        var classifications = 0
        val answers = ArrayDeque<Float>()
        lateinit var window: FloatArray
        lateinit var mels: FloatArray
        lateinit var features: FloatArray
        lateinit var firstFeatures: FloatArray

        override fun mel(window: FloatArray): FloatArray {
            this.window = window.copyOf()
            step++
            return FloatArray(8 * 32) { step * 10f }
        }

        override fun embed(mels: FloatArray): FloatArray {
            this.mels = mels.copyOf()
            return FloatArray(96) { mels.last() }
        }

        override fun probability(features: FloatArray): Float {
            classifications++
            this.features = features.copyOf()
            if (classifications == 1) firstFeatures = this.features
            return answers.removeFirstOrNull() ?: probability
        }
    }

    @Test fun cachedSilentHopsAllowImmediateDetectionAndResetAfterPlaybackWithoutKeepingSpeech() {
        val model = Features()
        model.silence = WakeStream.prime(model)
        assertEquals(16, model.step)
        assertEquals(0, model.classifications)
        assertTrue(model.window.all { it == 0f })
        val stream = WakeStream(model)
        assertTrue(stream.accept(voice, 80))
        assertEquals(17, model.step)
        assertArrayEquals(FloatArray(16 * 96) { (it / 96) + 4f }, model.features, 0f)
        val silentRows = model.mels.copyOfRange(0, 68 * 32)

        repeat(10) { assertFalse(stream.accept(voice, 160L + it * 80L, blocked = true)) }
        assertEquals(17, model.step) // No repeated priming or inference during playback.
        assertFalse(stream.accept(silence, 960))
        assertEquals(1, model.classifications) // Real speech hangover did not survive the reset.
        assertFalse(stream.accept(voice, 1040, blocked = true))
        assertTrue(stream.accept(voice, 80 + WakeStream.COOLDOWN_MS))
        assertTrue(model.window.take(480).all { it == 0f })
        assertArrayEquals(silentRows, model.mels.copyOfRange(0, 68 * 32), 0f)
        assertArrayEquals(FloatArray(15 * 96) { (it / 96) + 4f }, model.features.copyOf(15 * 96), 0f)
        assertEquals(21f, model.features.last(), 0f)

        val next = WakeStream(model)
        assertTrue(next.accept(voice, 80))
        assertArrayEquals(silentRows, model.mels.copyOfRange(0, 68 * 32), 0f)
        assertEquals(20, model.step)
    }

    @Test fun signedSamplesOverlapMelScalingAndEmbeddingOrderMatchTheTrainingContract() {
        val model = Features(WakeStream.THRESHOLD)
        val stream = WakeStream(model)
        val frame = ShortArray(1280) { (it - 1000).toShort() }
        frame[1279] = Short.MIN_VALUE
        assertFalse(stream.accept(frame, 80))
        assertEquals(1760, model.window.size)
        assertEquals(-1000f, model.window[480], 0f)
        assertEquals(-32768f, model.window.last(), 0f)
        assertEquals(76 * 32, model.mels.size)
        assertTrue(model.mels.take(68 * 32).all { it == 1f })
        assertTrue(model.mels.takeLast(8 * 32).all { it == 3f })
        assertFalse(stream.accept(voice, 160))
        assertEquals(-200f, model.window.first(), 0f)
        assertEquals(-32768f, model.window[479], 0f)
        assertEquals(90f, model.window[480], 0f)
        for (i in 3..15) assertFalse(stream.accept(voice, 80L * i))
        assertEquals(0, model.classifications)
        assertTrue(stream.accept(voice, 1280))
        assertEquals(16 * 96, model.firstFeatures.size)
        assertArrayEquals(FloatArray(16 * 96) { (it / 96) + 3f }, model.firstFeatures, 0f)
    }

    @Test fun lowEnergyGatesTheClassifierAndPreservesPostSpeechPeaks() {
        val model = Features(0f)
        val stream = WakeStream(model)
        repeat(18) { stream.accept(ShortArray(1280) { 89 }, it * 80L) }
        assertEquals(0, model.classifications)
        assertFalse(stream.accept(voice, 1520))
        repeat(31) { stream.accept(silence, 1600L + it * 80) }
        assertEquals(32, model.classifications)
        stream.accept(silence, 4080)
        assertEquals(32, model.classifications)
    }

    @Test fun cooldownPersistsAcrossArmingAndScoresMustBeProbabilities() {
        val model = Features(WakeStream.THRESHOLD / 2)
        val stream = WakeStream(model)
        repeat(16) { assertFalse(stream.accept(voice, 80L * (it + 1))) }
        model.probability = WakeStream.THRESHOLD
        val hit = 1360L
        assertTrue(stream.accept(voice, hit))
        assertFalse(stream.accept(voice, hit + 80))
        val restarted = WakeStream(model, hit)
        repeat(15) { assertFalse(restarted.accept(voice, hit + (it + 1) * 80L)) }
        assertFalse(restarted.accept(voice, hit + WakeStream.COOLDOWN_MS - 1))
        assertTrue(restarted.accept(voice, hit + WakeStream.COOLDOWN_MS))
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, -0.01f, 1.01f)) {
            model.probability = invalid
            assertThrows(IllegalStateException::class.java) { restarted.accept(voice, 10_000) }
        }
        assertThrows(IllegalArgumentException::class.java) { stream.accept(ShortArray(1279), 20_000) }
    }

    @Test fun assistantPlaybackAndTailResetAllOverlappingFeaturesEvenAfterLateCallbacks() {
        val model = Features()
        val stream = WakeStream(model)
        val playback = WakePlayback()
        repeat(15) { assertFalse(stream.accept(voice, it * 80L)) }
        playback.begin("old")
        assertFalse(stream.accept(voice, 1200, playback.blocks(1200)))
        playback.begin("current")
        assertFalse(playback.finish("old", 1270))
        assertTrue(playback.blocks(1280))
        assertTrue(playback.finish("current", 1280))
        assertTrue(playback.blocks(1629))
        assertFalse(playback.blocks(1630))
        assertFalse(stream.accept(voice, 1600, playback.blocks(1600)))
        assertFalse(stream.accept(voice, 1680, playback.blocks(1680)))
        assertTrue(model.window.take(480).all { it == 0f })
        assertTrue(model.mels.take(68 * 32).all { it == 1f })
        repeat(14) { assertFalse(stream.accept(voice, 1760L + it * 80)) }
        assertEquals(0, model.classifications)
        assertTrue(stream.accept(voice, 2880))
    }

    @Test fun onlyTheFirstUnreadCommandSamplesReachOneConsumer() {
        // Deliberately split reads across non-frame boundaries and transition to 512-sample VAD reads.
        val prefix = ShortArray(16 * 1280) { -1200 }
        val command = ShortArray(1536) { (it + 1).toShort() }
        val samples = prefix + command
        var offset = 0
        var releases = 0
        val mic = WakeInput({ dst, start, length ->
            val n = minOf(187, length, samples.size - offset)
            samples.copyInto(dst, start, offset, offset + n)
            offset += n
            n
        }) { releases++ }
        val arm = WakeArm()
        assertTrue(arm.attach(mic))
        val model = Features(0f)
        model.answers.add(1f) // Only the real hit passes. Neither zero-padded prefix qualifies.
        val stream = WakeStream(model)
        val pcm = ShortArray(1280)
        for (i in 1..16) {
            assertEquals(1280, mic.read(pcm))
            assertEquals(i == 16, stream.accept(pcm, i * 80L))
        }
        val consumer = checkNotNull(arm.take()).withCommandPrefix(stream.takeCommandPrefix())
        assertNull(arm.take())
        arm.close()
        assertEquals(0, releases)
        val chunk = ShortArray(512)
        for (i in 0..2) {
            assertEquals(512, consumer.read(chunk))
            assertArrayEquals(command.copyOfRange(i * 512, (i + 1) * 512), chunk)
        }
        consumer.close()
        consumer.close()
        assertEquals(1, releases)
        assertEquals(0, consumer.read(chunk))
    }

    private fun primed() = Features(0f).also { it.silence = WakeStream.prime(it) }

    @Test fun onlyARealHitMayCheckEarlierCutsAndTheLongestVerifiedCutWins() {
        val before = ShortArray(1280) { -1358 }
        val last = ShortArray(1280) { (it + 921).toShort() }
        val threshold = WakeStream.THRESHOLD
        for (expected in listOf(2, 1, 0)) {
            val model = primed()
            val stream = WakeStream(model)
            repeat(5) { assertFalse(stream.accept(voice, 80L * (it + 1))) }
            assertFalse(stream.accept(before, 480))
            assertEquals(6, model.classifications)
            assertEquals(22, model.step)
            assertTrue(stream.takeCommandPrefix().isEmpty())
            model.answers.add(1f)
            model.answers.add(if (expected == 2) threshold else threshold - 0.001f)
            model.answers.add(if (expected == 1) threshold else 0.01f)
            assertTrue(stream.accept(last, 560))
            assertEquals(1f, stream.score, 0f)
            assertEquals(if (expected == 2) 8 else 9, model.classifications)
            assertEquals(if (expected == 2) 25 else 26, model.step)
            assertTrue(model.window.drop(480).all { it == 0f })
            assertEquals(if (expected == 2) 0f else -1358f, model.window.first(), 0f)
            assertArrayEquals((before + last).takeLast(expected * 1280).toShortArray(), stream.takeCommandPrefix())
            assertTrue(stream.takeCommandPrefix().isEmpty())
            assertFalse(stream.accept(voice, 640)) // The live overlap still contains the real final hop.
            assertEquals(last.last().toFloat(), model.window[479], 0f)
        }
    }

    @Test fun alternateCutHasItsOwnEnergyGateAndCannotActivateOnSilenceOrARealMiss() {
        val model = primed()
        val stream = WakeStream(model)
        repeat(6) { assertFalse(stream.accept(silence, (it + 1) * 80L)) }
        model.probability = 1f
        assertTrue(stream.accept(voice, 560))
        assertEquals(1, model.classifications) // No energy before either cut.
        assertTrue(stream.takeCommandPrefix().isEmpty())
        val miss = primed()
        val rejected = WakeStream(miss)
        repeat(6) { assertFalse(rejected.accept(voice, (it + 1) * 80L)) }
        miss.answers.addAll(listOf(0.98f, 1f, 1f))
        assertFalse(rejected.accept(voice, 560))
        assertEquals(7, miss.classifications)
        assertTrue(rejected.takeCommandPrefix().isEmpty())
    }

    @Test fun prefixCannotCrossStartPlaybackCooldownOrAnEarlierHit() {
        fun detect(hops: Int, prior: Long? = null, now: Long = 3000L): WakeStream {
            val model = primed()
            val stream = WakeStream(model, prior)
            repeat(8) { assertFalse(stream.accept(voice, now - (hops + 8 - it) * 80L)) }
            assertFalse(stream.accept(voice, now - hops * 80L, blocked = true))
            repeat(hops - 1) { assertFalse(stream.accept(voice, now - (hops - 1 - it) * 80L)) }
            model.probability = 1f
            assertTrue(stream.accept(voice, now))
            return stream
        }
        assertEquals(0, detect(5).takeCommandPrefix().size)
        assertEquals(1280, detect(6).takeCommandPrefix().size)
        assertEquals(2560, detect(7).takeCommandPrefix().size)
        val end = 2000 + WakeStream.COOLDOWN_MS
        assertEquals(0, detect(7, 2000, end).takeCommandPrefix().size)
        assertEquals(1280, detect(7, 2000, end + 80).takeCommandPrefix().size)
        assertEquals(2560, detect(7, 2000, end + 160).takeCommandPrefix().size)
        val model = primed()
        val delayed = WakeStream(model, 2000)
        repeat(6) { assertFalse(delayed.accept(voice, 2080L + it * 80L)) }
        model.probability = 1f
        assertTrue(delayed.accept(voice, end + 500))
        assertTrue(delayed.takeCommandPrefix().isEmpty()) // Both cutoffs occurred during cooldown.
        val blocked = detect(7)
        assertFalse(blocked.accept(voice, 3080, blocked = true))
        assertTrue(blocked.takeCommandPrefix().isEmpty())
        val late = detect(7)
        assertFalse(late.accept(voice, 3080))
        assertTrue(late.takeCommandPrefix().isEmpty())
        val discontinuous = detect(7)
        assertTrue(discontinuous.accept(voice, 8000))
        assertTrue(discontinuous.takeCommandPrefix().isEmpty())
    }

    @Test fun commandPrefixIsDrainedBeforePartialRecorderReadsAndClearedOnStop() {
        val command = ShortArray(4410) { (it - 3200).toShort() }
        var cursor = 2560
        var releases = 0
        val input = WakeInput({ dst, start, length ->
            val n = minOf(79, length, command.size - cursor)
            command.copyInto(dst, start, cursor, cursor + n)
            cursor += n
            n
        }) { releases++ }
        val prefix = command.copyOf(cursor)
        val consumer = input.withCommandPrefix(prefix)
        val block = ShortArray(441)
        repeat(10) {
            assertEquals(block.size, consumer.read(block))
            assertArrayEquals(command.copyOfRange(it * block.size, (it + 1) * block.size), block)
            if (it < 5) assertEquals(2560, cursor)
        }
        assertTrue(prefix.all { it == 0.toShort() })
        consumer.close()
        input.close()
        assertEquals(1, releases)
        val cancelled = WakeInput({ _, _, _ -> error("Stop must prevent reads") }) { releases++ }
        val pending = voice.copyOf()
        cancelled.withCommandPrefix(pending).close()
        assertTrue(pending.all { it == 0.toShort() })
        assertEquals(0, cancelled.read(block))
        assertEquals(2, releases)
    }

    @Test fun stopCancelsPendingStartupPendingHandoffAndBlockedReads() {
        var releases = 0
        val cancelled = WakeArm()
        cancelled.close()
        assertFalse(cancelled.attach(WakeInput({ _, _, _ -> 0 }) { releases++ }))
        assertEquals(1, releases)
        assertNull(cancelled.take())

        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val active = WakeArm()
        val input = WakeInput({ _, _, length ->
            entered.countDown()
            unblock.await(2, TimeUnit.SECONDS)
            length
        }) {
            releases++
            unblock.countDown()
        }
        assertTrue(active.attach(input))
        var count = -1
        val worker = thread { count = input.read(ShortArray(1280)) }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        active.close()
        worker.join(2000)
        assertFalse(worker.isAlive)
        assertEquals(0, count)
        assertEquals(2, releases)
        assertNull(active.take())
    }
}
