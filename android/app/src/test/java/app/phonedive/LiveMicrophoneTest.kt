package app.phonedive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LiveMicrophoneTest {
    private fun pcm(samples: ShortArray) = ByteBuffer.allocate(samples.size * 2)
        .order(ByteOrder.LITTLE_ENDIAN).also { it.asShortBuffer().put(samples) }.array()

    @Test fun postTriggerInputPreservesTheFirstSamplesAndLevel() {
        val samples = shortArrayOf(300, -300, 600, -600)
        assertArrayEquals(pcm(samples), LivePcm(16_000, 16_000).encode(samples, samples.size))
        assertArrayEquals(pcm(samples), LivePcm(24_000, 24_000).encode(samples, samples.size))
        assertEquals(0f, LivePcm.level(byteArrayOf(0, 0)), 0f)
        assertEquals(1f, LivePcm.level(pcm(shortArrayOf(-900, 900))), 0f)
        assertEquals(10f, LivePcm.level(pcm(shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE))), 0f)
    }

    @Test fun realtimeResamplingIsContinuousAcrossOddReadsAndResetsAtPlayback() {
        val samples = shortArrayOf(300, 600, 900, 1200)
        val expected = pcm(shortArrayOf(300, 300, 500, 700, 900, 1100))
        val encoder = LivePcm(16_000, 24_000)
        val first = encoder.encode(samples, 1)
        val rest = encoder.encode(samples.copyOfRange(1, 4), 3)
        assertArrayEquals(expected, first + rest)
        assertArrayEquals(expected, LivePcm(16_000, 24_000).encode(samples, 4))
        encoder.reset()
        assertArrayEquals(pcm(shortArrayOf(-600, -600)), encoder.encode(shortArrayOf(-600), 1))
    }

    @Test fun wakeHandoffExcludesPlaybackAndClosesTheRecorderExactlyOnce() {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val done = CountDownLatch(1)
        val released = AtomicInteger()
        val frames = mutableListOf<ByteArray>()
        var reads = 0
        val input = WakeInput({ destination, offset, count ->
            destination.fill(if (reads++ == 0) 3300 else 900, offset, offset + count)
            count
        }) { released.incrementAndGet() }
        lateinit var mic: LiveMicrophone
        mic = LiveMicrophone(scope, 24_000, {}, {
            frames += it
            assertTrue(mic.stop())
            done.countDown()
        }, { error("Unexpected read failure") })
        try {
            // Playback ends during the first blocking read. None of that frame can be forwarded.
            mic.start(comm = false, wake = input) { reads == 0 }
            assertTrue(done.await(4, TimeUnit.SECONDS))
            assertArrayEquals(pcm(ShortArray(2400) { 900 }), frames.single())
            assertEquals(2, reads)
            mic.stop()
            assertEquals(1, released.get())
        } finally {
            mic.stop()
            scope.cancel()
        }
    }

    @Test fun stopWhileReadingDoesNotForwardTheInFlightFrame() {
        val parent = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + parent)
        val entered = CountDownLatch(1)
        val unblocked = CountDownLatch(1)
        val frames = AtomicInteger()
        val input = WakeInput({ _, _, count ->
            entered.countDown()
            check(unblocked.await(4, TimeUnit.SECONDS))
            count
        }) { unblocked.countDown() }
        val mic = LiveMicrophone(scope, 16_000, {}, { frames.incrementAndGet() }, { error("Unexpected failure") })
        try {
            mic.start(false, input) { false }
            assertTrue(entered.await(4, TimeUnit.SECONDS))
            assertFalse(mic.stop())
            runBlocking { parent.children.forEach { it.join() } }
            assertEquals(0, frames.get())
            assertEquals(0L, unblocked.count)
        } finally {
            mic.stop()
            scope.cancel()
        }
    }

    @Test fun stopBeforeDispatchStillReleasesTheHandoff() {
        val executor = Executors.newSingleThreadExecutor()
        val releaseThread = CountDownLatch(1)
        executor.submit { releaseThread.await(4, TimeUnit.SECONDS) }
        executor.asCoroutineDispatcher().use { dispatcher ->
            val scope = CoroutineScope(dispatcher + SupervisorJob())
            val released = AtomicInteger()
            val reads = AtomicInteger()
            val input = WakeInput({ _, _, _ -> reads.incrementAndGet() }) { released.incrementAndGet() }
            val mic = LiveMicrophone(scope, 16_000, {}, {}, {})
            try {
                mic.start(false, input) { false }
                mic.stop()
                assertEquals(1, released.get())
                assertEquals(0, reads.get())
            } finally {
                scope.cancel()
                releaseThread.countDown()
            }
        }
    }

    @Test fun disarmingPurgesOnlyPendingAudioAndPreservesFifoForTheNextTurn() {
        val pending = LivePendingMessages()
        val sent = mutableListOf<String>()
        pending.enqueue("typed", false)
        pending.enqueue("cancelled audio", true)
        pending.mute()
        pending.enqueue("first", true)
        pending.enqueue("second", true)
        pending.flush(true) { sent += it }
        assertEquals(listOf("typed", "first", "second"), sent)
        pending.enqueue("late frame", true)
        pending.flush(false) { sent += it }
        pending.flush(true) { sent += it }
        assertEquals(3, sent.size)
    }

    @Test fun anOverlongHandshakeCannotDeliverAClippedCommand() {
        val pending = LivePendingMessages(limit = 2)
        val sent = mutableListOf<String>()
        assertTrue(pending.enqueue("do not", true))
        assertTrue(pending.enqueue("typed", false))
        assertFalse(pending.enqueue("delete", true))
        assertFalse(pending.enqueue("that file", true))
        assertTrue(pending.audioLost)
        pending.flush(true) { sent += it }
        assertEquals(listOf("typed"), sent)
        pending.mute()
        assertTrue(pending.enqueue("new turn", true))
        pending.flush(true) { sent += it }
        assertEquals(listOf("typed", "new turn"), sent)
    }

    @Test fun aReleasedHoldCanFinishSetupWithoutOpeningTheMicAgain() {
        val pending = LivePendingMessages()
        pending.enqueue("typed", false)
        pending.enqueue("held beginning", true, 4800)
        pending.enqueue("held ending", true, 4800)
        pending.submitHeld("synthetic silence", 31200)
        pending.submitHeld("duplicate release")
        assertTrue(pending.hasSubmittedAudio)
        pending.enqueue("later unsent audio", true, 4800)
        val sent = mutableListOf<Pair<String, Int>>()
        pending.flushWithSizes(allowAudio = false) { json, size -> sent += json to size }
        assertEquals(listOf("typed" to 0, "held beginning" to 4800, "held ending" to 4800,
            "synthetic silence" to 31200), sent)
        assertFalse(pending.hasSubmittedAudio)
        pending.flush(true) { error("Duplicate delivery") }
    }

    @Test fun stopMuteAndOverflowPreventALateReleaseFromBeingDelivered() {
        for (reason in listOf("stop", "mute", "overflow")) {
            val pending = LivePendingMessages(limit = 2)
            pending.submitHeld("no frames")
            assertFalse(pending.hasSubmittedAudio)
            pending.enqueue("command", true)
            pending.submitHeld("audio end")
            when (reason) {
                "stop" -> pending.clear()
                "mute" -> pending.mute()
                "overflow" -> assertFalse(pending.enqueue("too late", true))
            }
            assertFalse(pending.hasSubmittedAudio)
            pending.flush(true) { error("Stale audio survived $reason") }
        }
    }

    @Test fun skydiveWakeAndSmartStayMutedUntilActivatedIncludingOnReconnect() {
        for (mode in listOf("wake", "smart")) {
            val calls = mutableListOf<Boolean>()
            val mic = SkydiveMicrophone(mode, { enabled, done -> calls += enabled; done() }, { _, _ -> })
            mic.connect(0.0)
            mic.reset()
            mic.connect(1.0)
            assertFalse(mic.requested)
            assertTrue(calls.isEmpty())
            mic.request(true, hold = true, now = 2.0)
            assertEquals(listOf(true), calls)
            assertFalse(mic.shouldSleep(200.0, 4.0, 8))
            mic.releaseHold(allowHandsFree = true, now = 201.0)
            assertFalse(mic.shouldSleep(208.0, 203.0, 8))
            assertTrue(mic.shouldSleep(211.0, 203.0, 8))
            mic.request(false, hold = false, now = 211.0)
            assertEquals(listOf(true, false), calls)
            mic.request(true, hold = false, now = 212.0)
            mic.reset()
            mic.connect(230.0)
            assertFalse(mic.requested)
            assertEquals(listOf(true, false, true), calls)
        }
    }

    @Test fun skydivePreservesLiveMuteAndRejectsTypeOnlyInput() {
        val calls = mutableListOf<Boolean>()
        fun build(mode: String) = SkydiveMicrophone(mode, { enabled, done -> calls += enabled; done() }, { _, _ -> })
        val typed = build("type")
        typed.request(true, hold = true, now = 0.0)
        typed.connect(1.0)
        assertFalse(typed.requested)
        assertTrue(calls.isEmpty())
        val live = build("live")
        live.connect(1.0)
        assertTrue(live.requested)
        assertFalse(live.shouldSleep(100.0, 1.0, 0))
        live.request(false, hold = false, now = 101.0)
        live.reset()
        live.connect(102.0)
        assertEquals(listOf(true, false), calls)
    }

    @Test fun skydiveTypedStartInLiveModeRequiresExplicitActivation() {
        val calls = mutableListOf<Boolean>()
        val mic = SkydiveMicrophone("live", { enabled, done -> calls += enabled; done() },
            { _, _ -> }, allowHandsFree = false)
        mic.connect(0.0)
        mic.reset()
        mic.connect(1.0)
        assertFalse(mic.requested)
        assertTrue(calls.isEmpty())
        mic.request(true, hold = false, now = 2.0)
        assertTrue(mic.requested)
        assertEquals(listOf(true), calls)
    }

    @Test fun skydiveRestoresMuteOnReleaseEvenBeforeWebRtcConnects() {
        for (mode in listOf("live", "smart", "wake")) {
            val calls = mutableListOf<Boolean>()
            val mic = SkydiveMicrophone(mode, { enabled, done -> calls += enabled; done() },
                { _, _ -> }, allowHandsFree = false)
            mic.request(true, hold = true, now = 0.0)
            mic.releaseHold(allowHandsFree = false, now = 1.0)
            mic.connect(2.0)
            assertFalse(mic.requested)
            assertTrue(calls.isEmpty())
            mic.request(true, hold = true, now = 3.0)
            mic.releaseHold(allowHandsFree = false, now = 4.0)
            assertFalse(mic.requested)
            mic.reset()
            mic.connect(5.0)
            assertEquals(listOf(true, false), calls)
        }
    }
}
