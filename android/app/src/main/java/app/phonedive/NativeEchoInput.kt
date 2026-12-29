package app.phonedive

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Hardware Acoustic Echo Canceler (AEC) pipe for Android 13+ `SpeechRecognizer` (`EXTRA_AUDIO_SOURCE`).
 * Keeps one `VOICE_COMMUNICATION` `AudioRecord` + `AcousticEchoCanceler` warm across utterances so the
 * echo filter stays trained even while YouTube/music/TTS plays out loud, without modifying global audio mode.
 */
@TargetApi(33)
internal class NativeEchoInput private constructor(
    private val input: WakeInput,
    private val onFailure: (String) -> Unit,
    private val onLevel: (Float) -> Unit,
) : Closeable {

    companion object {
        private const val RATE = 16_000
        private const val FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val TAG = "PhoneDive"

        /** The same recognizer pipe can consume a post-keyword recorder without opening a second mic. */
        fun fromWake(input: WakeInput, onFailure: (String) -> Unit, onLevel: (Float) -> Unit) =
            NativeEchoInput(input, onFailure, onLevel)

        @SuppressLint("MissingPermission")
        fun open(onFailure: (String) -> Unit, onLevel: (Float) -> Unit): NativeEchoInput {
            check(AcousticEchoCanceler.isAvailable()) { "no device echo canceler" }
            val minimum = AudioRecord.getMinBufferSize(RATE, CHANNEL, FORMAT)
            check(minimum > 0) { "unsupported microphone format" }
            val mic = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(RATE)
                        .setChannelMask(CHANNEL)
                        .setEncoding(FORMAT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minimum, 6400))
                .build()
            var aec: AcousticEchoCanceler? = null
            try {
                aec = checkNotNull(AcousticEchoCanceler.create(mic.audioSessionId)) { "echo filter unavailable" }
                if (!aec.enabled) aec.enabled = true
                check(aec.enabled) { "echo filter disabled" }
                mic.startRecording()
                check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "microphone unavailable" }
                L.i(TAG, "Native AEC enabled (session=${mic.audioSessionId})")
                return NativeEchoInput(mic.asWakeInput { aec.release() }, onFailure, onLevel)
            } catch (e: Exception) {
                runCatching { aec?.release() }
                runCatching { mic.release() }
                throw e
            }
        }
    }

    @Volatile private var closed = false
    private var started = false
    private var reader: ParcelFileDescriptor? = null
    private var writer: ParcelFileDescriptor? = null
    @Volatile var streamStarted = false
        private set

    @Synchronized
    fun attach(intent: Intent) {
        check(!closed)
        detach()
        streamStarted = false
        val pair = ParcelFileDescriptor.createPipe()
        reader = pair[0]
        writer = pair[1]
        // If this fails, the caller closes the pipe. Stop must not hang behind a stalled reader.
        val flags = Os.fcntlInt(pair[1].fileDescriptor, OsConstants.F_GETFL, 0)
        Os.fcntlInt(pair[1].fileDescriptor, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, reader)
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, FORMAT)
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
        // A fresh wake input must retain its first samples until a reader can receive them.
        if (!started) {
            started = true
            start()
        }
    }

    @Synchronized
    private fun detach() {
        runCatching { writer?.close() }
        runCatching { reader?.close() }
        writer = null
        reader = null
    }

    /** Preserve startup audio while the service binds, bounded by the recorder's one-second buffer. */
    private fun send(pipe: ParcelFileDescriptor, buf: ByteArray): Boolean {
        var offset = 0
        val deadline = SystemClock.uptimeMillis() + 800L
        while (offset < buf.size && !closed) {
            if (synchronized(this) { writer !== pipe }) return true // A new turn replaced this pipe.
            try {
                val n = Os.write(pipe.fileDescriptor, buf, offset, buf.size - offset)
                if (n <= 0) return false
                offset += n
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EAGAIN || SystemClock.uptimeMillis() >= deadline) return false
                SystemClock.sleep(10L)
            } catch (_: Exception) {
                return false
            }
        }
        return true
    }

    private fun start() {
        val worker = Thread({
            val buf = ByteArray(1280) // 40ms @ 16kHz 16-bit mono
            val pcm = ShortArray(buf.size / 2)
            val words = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var previous: ParcelFileDescriptor? = null
            var writtenTotal = 0
            while (!closed) {
                val count = try { input.read(pcm) } catch (_: RuntimeException) { -1 }
                if (count != pcm.size) {
                    if (!closed) onFailure("AudioRecord read failed")
                    break
                }
                val pipe = synchronized(this) { writer } ?: continue
                if (previous !== pipe) {
                    previous = pipe
                    writtenTotal = 0
                }
                words.rewind()
                words.put(pcm)
                onLevel(LivePcm.level(buf))
                val wrote = send(pipe, buf)
                if (synchronized(this) { writer !== pipe }) continue
                if (!wrote) {
                    if (!closed) onFailure("speech service is not reading the audio pipe")
                    break
                }
                writtenTotal += buf.size
                if (writtenTotal > 24_576) streamStarted = true
            }
        }, "Mojo-SpeechPipe")
        worker.isDaemon = true
        worker.start()
    }

    override fun close() {
        if (closed) return
        closed = true
        detach()
        input.close()
    }
}

/**
 * Self-speech echo guard: filters out Mojo's own TTS words picked up by the microphone
 * while letting real user interruptions ("stop", "wait", "no, the second one") pass immediately.
 */
object EchoFilter {
    private const val SHARE = 0.6

    fun isEcho(heard: String, spoken: String): Boolean {
        val words = Words.norm(heard).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val said = Words.norm(spoken).split(' ').filter { it.isNotEmpty() }.toSet()
        if (said.isEmpty()) return false
        val shared = words.count { it in said }
        return shared >= SHARE * words.size
    }

    /** Delayed echo needs a multi-word phrase match so short fresh commands ("stop", "back") stay instant. */
    fun isDelayedEcho(heard: String, spoken: String): Boolean {
        val words = Words.norm(heard).split(' ').filter { it.isNotEmpty() }
        val said = Words.norm(spoken).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty() || said.isEmpty()) return false
        if (words == said) return true
        if (words.size < 3 || words.size > said.size) return false
        for (i in 0..(said.size - words.size)) {
            if (said.subList(i, i + words.size) == words) return true
        }
        return false
    }

    /** Two replies conveying nearly the same text (avoids repeating spoken feedback). */
    fun sameMessage(a: String, b: String): Boolean {
        val x = Words.norm(a).split(' ').filter { it.isNotEmpty() }.toSet()
        val y = Words.norm(b).split(' ').filter { it.isNotEmpty() }.toSet()
        if (x.isEmpty() || y.isEmpty()) return false
        val common = x.intersect(y).size
        return common >= 0.7 * minOf(x.size, y.size)
    }
}
