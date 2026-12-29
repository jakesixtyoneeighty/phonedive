package app.phonedive

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * One source per Live turn. A wake turn reads the next samples from the detector's still-running
 * recorder, including while the socket connects. A manual turn opens the selected native source.
 */
internal class LiveMicrophone(
    private val scope: CoroutineScope,
    private val rate: Int,
    private val onRms: (Float) -> Unit,
    private val onPcm: (ByteArray) -> Unit,
    private val onFailure: () -> Unit,
) {
    private class Capture(val wake: WakeInput?, val blocked: () -> Boolean) {
        var job: Job? = null
        var native: AudioRecord? = null
        var emitted = false
    }

    @Volatile private var current: Capture? = null

    @Synchronized
    fun start(comm: Boolean, wake: WakeInput?, blocked: () -> Boolean) {
        stop()
        val capture = Capture(wake, blocked)
        current = capture
        capture.job = scope.launch {
            try {
                if (wake != null) stream(capture, WakeStream.RATE, wake::read)
                else record(capture, comm)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed or closed old recorder must not turn off a later activation.
                scope.launch(Dispatchers.Main) { if (current === capture) onFailure() }
            } finally {
                wake?.close()
            }
        }.also { job ->
            // The parent may have been cancelled before the coroutine body ran.
            job.invokeOnCompletion { wake?.close() }
        }
    }

    /** Stops capture before returning and reports whether this turn emitted any complete PCM. */
    @Synchronized
    fun stop(): Boolean {
        val old = current ?: return false
        current = null
        old.job?.cancel()
        old.wake?.close()
        // Unblock a blocking read before wake detection or another provider takes over.
        releaseResource { old.native?.stop() }
        return old.emitted
    }

    private inline fun releaseResource(release: () -> Unit) {
        try {
            release()
        } catch (_: RuntimeException) {
            // Stop and worker cleanup can overlap. Always release the remaining resources.
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun record(capture: Capture, comm: Boolean) {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(rate, channel, format)
        check(minimum > 0)
        val source = if (comm) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.MIC
        // The previous owner can take a moment to release the microphone.
        repeat(6) {
            currentCoroutineContext().ensureActive()
            val rec = runCatching {
                AudioRecord(source, rate, channel, format, maxOf(minimum * 2, rate * 8 / 10))
            }.getOrNull()
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                rec?.release()
                delay(150)
                return@repeat
            }
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            try {
                if (comm && AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(rec.audioSessionId)
                    aec?.enabled = true
                }
                if (comm && NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(rec.audioSessionId)
                    ns?.enabled = true
                }
                synchronized(this) {
                    if (current !== capture) return
                    rec.startRecording()
                    check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    capture.native = rec
                }
                stream(capture, rate) { rec.read(it, 0, it.size) }
                return
            } finally {
                synchronized(this) { capture.native = null }
                releaseResource { rec.stop() }
                releaseResource { rec.release() }
                releaseResource { aec?.release() }
                releaseResource { ns?.release() }
            }
        }
        error("No microphone available")
    }

    private suspend fun stream(capture: Capture, inputRate: Int, read: (ShortArray) -> Int) {
        val samples = ShortArray(inputRate / 10) // 100 ms of mono PCM16
        val encoder = LivePcm(inputRate, rate)
        while (current === capture) {
            currentCoroutineContext().ensureActive()
            val muted = capture.blocked()
            val count = read(samples)
            if (current !== capture) return
            check(count > 0)
            // Drop the whole frame if it overlaps either edge of playback.
            if (muted || capture.blocked()) {
                encoder.reset()
                continue
            }
            val bytes = encoder.encode(samples, count)
            synchronized(this) {
                // A read can finish after Stop, or even after a fresh activation.
                if (current !== capture) return
                onRms(LivePcm.level(bytes))
                capture.emitted = true
                onPcm(bytes)
            }
        }
    }
}

/** Native PCM16 or streaming 3:2 interpolation for the OpenAI 24 kHz input. */
internal class LivePcm(inputRate: Int, outputRate: Int) {
    private val upsample = inputRate != outputRate
    private var previous: Int? = null
    private var odd = false

    init {
        require(!upsample || inputRate == 16_000 && outputRate == 24_000)
    }

    fun reset() {
        previous = null
        odd = false
    }

    fun encode(samples: ShortArray, count: Int): ByteArray {
        val outCount = if (upsample) count + (count + if (odd) 0 else 1) / 2 else count
        val out = ByteBuffer.allocate(outCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        if (!upsample) out.asShortBuffer().put(samples, 0, count)
        else for (i in 0 until count) {
            val sample = samples[i].toInt()
            val last = previous ?: sample
            if (odd) out.putShort(((last + 2 * sample) / 3).toShort())
            else {
                out.putShort(((2 * last + sample) / 3).toShort())
                out.putShort(samples[i])
            }
            previous = sample
            odd = !odd
        }
        return out.array()
    }

    companion object {
        /** Same 0–10 meter scale for WebRTC, Live and Realtime. */
        fun level(pcm: ByteArray): Float {
            val count = pcm.size / 2
            if (count == 0) return 0f
            var sum = 0L
            for (i in 0 until count) {
                val sample = (pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff)
                sum += sample * sample
            }
            return (sqrt(sum.toDouble() / count) / 900).toFloat().coerceAtMost(10f)
        }
    }
}

/** Closing a mic during setup must drop its unsent PCM without discarding a typed request. */
internal class LivePendingMessages(private val limit: Int = 80) {
    private data class Message(val json: String, val microphone: Boolean, val pcmBytes: Int, var submitted: Boolean = false)
    private val messages = ArrayDeque<Message>()
    @Volatile var audioLost = false
        private set
    @Volatile var hasSubmittedAudio = false
        private set

    /** Keep the full command or reject it. Sending only the end can invert the user's intent. */
    fun enqueue(json: String, microphone: Boolean, pcmBytes: Int = 0): Boolean {
        if (microphone && audioLost) return false
        val overflow = messages.size >= limit && (microphone || messages.any { it.microphone })
        if (overflow) {
            messages.removeAll { it.microphone }
            hasSubmittedAudio = false
            audioLost = true
        }
        if (!microphone || !audioLost) {
            if (messages.size >= limit) messages.removeFirst()
            messages.addLast(Message(json, microphone, pcmBytes))
        }
        return !overflow
    }

    fun mute() {
        messages.removeAll { it.microphone }
        hasSubmittedAudio = false
        audioLost = false
    }

    /** A volume-key release submits the captured turn. Unlike a mute, that turn can finish
     * connecting after the recorder is off. Later frames never inherit this permission. */
    fun submitHeld(end: String, pcmBytes: Int = 0) {
        if (audioLost || messages.none { it.microphone && !it.submitted }) return
        for (message in messages) if (message.microphone) message.submitted = true
        messages.addLast(Message(end, true, pcmBytes, submitted = true))
        hasSubmittedAudio = true
    }

    fun flush(allowAudio: Boolean, send: (String) -> Unit) =
        flushWithSizes(allowAudio) { json, _ -> send(json) }

    fun flushWithSizes(allowAudio: Boolean, send: (String, Int) -> Unit) {
        for (message in messages) if (!message.microphone || message.submitted || allowAudio) send(message.json, message.pcmBytes)
        clear()
    }

    fun clear() {
        messages.clear()
        hasSubmittedAudio = false
    }
}
