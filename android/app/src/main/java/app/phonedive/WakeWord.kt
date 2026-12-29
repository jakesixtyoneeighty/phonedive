package app.phonedive

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.Executors

/** Interrupts reads and releases the hardware exactly once, including on cancellation. */
internal fun AudioRecord.asWakeInput(onRelease: () -> Unit = {}) = WakeInput(this::read) {
    try { stop() } catch (_: IllegalStateException) { /* Already stopped. */ }
    finally {
        try { onRelease() } finally { release() }
    }
}

/**
 * Opt-in, offline "Hey Mojo" detector. [WakeStream] owns the entire feature window and [WakeArm]
 * owns the recorder until a current, accepted detection. Only audio after a verified cut can leave.
 */
class WakeWord(
    private val context: Context,
    private val playbackActive: () -> Boolean,
    private val onArmed: () -> Unit,
    private val onProblem: (Int) -> Unit,
    private val onWake: (WakeInput) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "Mojo-WakeWord") }
    private var models: WakeModels? = null // worker only
    private var released = false
    @Volatile private var arm: WakeArm? = null
    @Volatile private var lastTriggerAt: Long? = null

    val active get() = arm?.active == true

    @Synchronized fun start() {
        if (arm != null || released) return
        unavailableReason(context)?.let { onProblem(it); return }
        val current = WakeArm()
        arm = current
        worker.execute { listen(current) }
    }

    @Synchronized fun stop() {
        val current = arm ?: return
        arm = null
        current.close() // Interrupt a blocking read without waiting on inference or network work.
    }

    @Synchronized fun release() {
        if (released) return
        released = true
        stop()
        worker.execute { models?.close(); models = null }
        worker.shutdown()
    }

    /** Only for engines that must reopen their own recorder. A continuous handoff needs no pause. */
    fun chime() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 65)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 95)
            main.postDelayed({ tg.release() }, 240)
        } catch (_: RuntimeException) { /* The visual listening status remains available. */ }
    }

    private fun loadModels() = WakeModels.load { name ->
        context.assets.open("wakeword/$name").use { it.readBytes() }
    }

    private fun listen(current: WakeArm) {
        if (current.cancelled) return
        var failure = R.string.wake_model_invalid
        var sent = false
        try {
            val model = models ?: loadModels().also { models = it }
            val stream = WakeStream(model, lastTriggerAt)
            failure = R.string.wake_mic_unavailable
            val input = openMic(current) ?: error("Microphone unavailable")
            if (!current.attach(input)) return
            main.post { if (arm === current && current.active) onArmed() }
            L.i(TAG, "Hey Mojo armed offline (threshold=${WakeStream.THRESHOLD})")
            val pcm = ShortArray(WakeStream.STEP)
            while (!current.cancelled) {
                failure = R.string.wake_mic_unavailable
                val blocked = playbackActive()
                check(input.read(pcm) == pcm.size)
                if (current.cancelled) return
                val now = SystemClock.elapsedRealtime()
                failure = R.string.wake_model_invalid
                if (!stream.accept(pcm, now, blocked = blocked || playbackActive())) continue
                // Until the main thread claims it, Stop still owns and can release the recorder.
                sent = main.post {
                    if (arm !== current) return@post
                    val command = current.take() ?: return@post
                    arm = null
                    if (playbackActive()) {
                        command.close()
                        start()
                    } else {
                        lastTriggerAt = now
                        L.i(TAG, "Hey Mojo detected, handing off command input")
                        onWake(command.withCommandPrefix(stream.takeCommandPrefix()))
                    }
                }
                return
            }
        } catch (e: Throwable) {
            if (e !is Exception && e !is LinkageError) throw e
            if (!current.cancelled) {
                L.w(TAG, "Hey Mojo stopped (${e.javaClass.simpleName})")
                if (failure == R.string.wake_model_invalid) invalidModel = true
                main.post {
                    if (arm === current) {
                        arm = null
                        onProblem(failure)
                    }
                }
            }
        } finally {
            if (!sent) {
                current.close()
                L.i(TAG, "Hey Mojo wake microphone released")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openMic(current: WakeArm): WakeInput? {
        val rate = WakeStream.RATE
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(rate, channel, format)
        if (minimum <= 0) return null
        // A recently stopped recognizer may take a moment to yield the hardware.
        repeat(4) { attempt ->
            if (current.cancelled) return null
            if (attempt > 0) Thread.sleep(150)
            if (current.cancelled) return null
            var rec: AudioRecord? = null
            try {
                // One second of hardware buffering accommodates dispatch and recognizer startup.
                val mic = AudioRecord(MediaRecorder.AudioSource.MIC, rate, channel, format, maxOf(minimum * 2, rate * 2))
                rec = mic
                check(mic.state == AudioRecord.STATE_INITIALIZED)
                if (current.cancelled) { mic.release(); return null }
                mic.startRecording()
                check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                return mic.asWakeInput()
            } catch (e: RuntimeException) {
                rec?.release()
                if (e is SecurityException) throw e
            }
        }
        return null
    }

    /** Debug-only, local s16le replay. Same windows, gating, threshold and cooldown, no mic or provider. */
    fun testPcmFile(path: String): String {
        if (!BuildConfig.DEBUG) return "disabled"
        return runCatching {
            loadModels().use { model ->
                val stream = WakeStream(model)
                val pcm = ShortArray(WakeStream.STEP)
                val bytes = ByteArray(pcm.size * 2)
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                var peak = 0f
                var first = -1L
                var commandPrefixMs = 0
                var hits = 0
                var ms = 0L
                File(path).inputStream().buffered().use { input ->
                    while (true) {
                        var read = 0
                        while (read < bytes.size) {
                            val n = input.read(bytes, read, bytes.size - read)
                            if (n <= 0) break
                            read += n
                        }
                        if (read != bytes.size) break
                        buf.rewind()
                        buf.get(pcm)
                        ms += WakeStream.STEP_MS
                        if (stream.accept(pcm, ms)) {
                            if (first < 0) {
                                first = ms
                                commandPrefixMs = stream.takeCommandPrefix().size * 1000 / WakeStream.RATE
                            }
                            hits++
                        }
                        peak = maxOf(peak, stream.score)
                    }
                }
                "duration_ms=$ms peak=${"%.6f".format(Locale.US, peak)} hits=$hits first_ms=$first threshold=${WakeStream.THRESHOLD} command_prefix_ms=$commandPrefixMs"
            }
        }.getOrElse { "PCM test failed (${it.javaClass.simpleName})" }
    }

    companion object {
        private const val TAG = "PhoneDive"
        @Volatile private var invalidModel = false

        /** Only packaged assets are selectable. Verify hashes, shapes and a dry run before arming. */
        fun unavailableReason(context: Context): Int? {
            if (invalidModel) return R.string.wake_model_invalid
            val packaged = runCatching { context.assets.list("wakeword")?.toSet() }.getOrNull().orEmpty()
            if (!packaged.containsAll(WakeModels.expectedHashes.keys)) {
                return R.string.wake_model_missing
            }
            return null
        }
    }
}
