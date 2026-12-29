package app.phonedive

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** The same recorder continues after a hit, with any independently verified command onset first. */
class WakeInput internal constructor(
    private val capture: (ShortArray, Int, Int) -> Int,
    private val release: () -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)
    @Volatile private var pending: ShortArray? = null
    private var offset = 0

    /** Transfer the one-use prefix before handing the recorder to its next consumer. */
    @Synchronized fun withCommandPrefix(samples: ShortArray): WakeInput {
        if (samples.isEmpty()) return this
        require(samples.size == WakeStream.STEP || samples.size == 2 * WakeStream.STEP)
        check(pending == null && offset == 0)
        if (closed.get()) samples.fill(0) else pending = samples
        return this
    }

    @Synchronized private fun consumePrefix(buf: ShortArray): Int {
        val samples = pending ?: return 0
        val count = minOf(buf.size, samples.size - offset)
        samples.copyInto(buf, 0, offset, offset + count)
        samples.fill(0, offset, offset + count)
        offset += count
        if (offset == samples.size) pending = null
        return count
    }

    /** Fills [buf] with 16 kHz mono PCM, or returns a short count at EOF or after Stop. */
    fun read(buf: ShortArray): Int {
        var count = if (pending != null) consumePrefix(buf) else 0
        while (!closed.get() && count < buf.size) {
            val n = capture(buf, count, buf.size - count)
            if (n <= 0 || closed.get()) break
            count += n
        }
        return if (closed.get()) 0 else count
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(this) {
            pending?.fill(0)
            pending = null
        }
        release()
    }
}

internal interface WakeFeatures {
    val silence: WakeStream.Silence? get() = null
    fun mel(window: FloatArray): FloatArray
    fun embed(mels: FloatArray): FloatArray
    fun probability(features: FloatArray): Float
}

/**
 * One stateful openWakeWord stream per arming or PCM test. No normalization of signed PCM.
 * A blocked frame invalidates the entire overlapping window, including the embedding history.
 */
internal class WakeStream private constructor(
    private val model: WakeFeatures,
    private var lastHitMs: Long?,
    private val initial: Silence?,
) {
    constructor(model: WakeFeatures, lastHitMs: Long? = null) : this(model, lastHitMs, model.silence)

    /** Only synthesized silence is shared. Each stream owns its writable copies. */
    class Silence(val mels: FloatArray, val features: FloatArray)

    /** Only the overlap, mel and embedding windows, and energy gate affect the next step. */
    private class Window {
        val overlap = FloatArray(OVERLAP)
        val mels = FloatArray(76 * BINS)
        val features = FloatArray(FRAMES * EMBEDDING)
        var frames = 0
        var hangover = 0
        var endedAtMs = 0L

        fun reset(initial: Silence?) {
            overlap.fill(0f)
            if (initial == null) {
                mels.fill(1f)
                features.fill(0f)
                frames = 0
            } else {
                initial.mels.copyInto(mels)
                initial.features.copyInto(features)
                frames = FRAMES
            }
            hangover = 0
            endedAtMs = 0L
        }

        val active get() = frames == FRAMES && hangover > 0
    }

    private val raw = FloatArray(STEP + OVERLAP)
    private var current = Window()
    private var previous = Window()
    private var earlier = Window()
    private val trial = Window()
    private val lastPcm = ShortArray(STEP)
    private var realSteps = 0
    private var dirty = false
    private var commandPrefix = EMPTY
    var score = 0f
        private set

    init { current.reset(initial) }

    private fun reset() {
        raw.fill(0f)
        lastPcm.fill(0)
        current.reset(initial)
        previous.reset(initial)
        earlier.reset(initial)
        trial.reset(initial)
        realSteps = 0
        dirty = false
    }

    /** Advance one hop. The trial can run in place without changing any real stream state. */
    private fun advance(from: Window, to: Window, pcm: ShortArray) {
        from.overlap.copyInto(raw)
        var power = 0L
        for (i in pcm.indices) {
            val sample = pcm[i].toInt()
            raw[OVERLAP + i] = sample.toFloat()
            power += sample * sample
        }
        raw.copyInto(to.overlap, 0, STEP)
        to.hangover = if (power >= 90L * 90 * STEP) 32 else maxOf(0, from.hangover - 1)

        val mel = model.mel(raw)
        check(mel.size == 8 * BINS)
        from.mels.copyInto(to.mels, 0, mel.size)
        for (i in mel.indices) to.mels[to.mels.size - mel.size + i] = mel[i] / 10f + 2f
        val embedding = model.embed(to.mels)
        check(embedding.size == EMBEDDING)
        from.features.copyInto(to.features, 0, EMBEDDING)
        embedding.copyInto(to.features, to.features.size - EMBEDDING)
        to.frames = minOf(FRAMES, from.frames + 1)
    }

    private fun verifiedBoundary(nowMs: Long, steps: Int): Boolean {
        // Require at least 400 ms of uninterrupted real input before the candidate cut.
        if (realSteps < MIN_PREFIX_STEPS + steps) return false
        val boundary = if (steps == 2) earlier else previous
        val last = lastHitMs
        // Delayed or backlogged reads can make wall-clock time diverge from the PCM timeline.
        val cutMs = minOf(boundary.endedAtMs, nowMs - steps * STEP_MS)
        if (last != null && cutMs - last < COOLDOWN_MS) return false
        advance(boundary, trial, ZEROS)
        if (steps == 2) advance(trial, trial, ZEROS)
        return trial.active && model.probability(trial.features) in THRESHOLD..1f
    }

    /** Available once, only on the real hit frame, and never before an independently proven cut. */
    fun takeCommandPrefix(): ShortArray = commandPrefix.also { commandPrefix = EMPTY }

    fun accept(pcm: ShortArray, nowMs: Long, blocked: Boolean = false): Boolean {
        require(pcm.size == STEP)
        score = 0f
        commandPrefix.fill(0)
        commandPrefix = EMPTY
        if (blocked) {
            if (dirty) reset()
            return false
        }
        // Rotate three preallocated windows. No inference for alternate cuts until a real hit.
        val next = earlier
        advance(current, next, pcm)
        next.endedAtMs = nowMs
        earlier = previous
        previous = current
        current = next
        realSteps = minOf(MIN_PREFIX_STEPS + 2, realSteps + 1)
        dirty = true
        score = if (current.active) model.probability(current.features) else 0f
        check(score in 0f..1f)
        val last = lastHitMs
        if (score < THRESHOLD || (last != null && nowMs - last < COOLDOWN_MS)) {
            pcm.copyInto(lastPcm)
            return false
        }
        // Replacing the final two hops (then just the last hop) with zeros must still pass
        // at this exact time. Neither proof can cause a trigger or change the real score.
        commandPrefix = when {
            verifiedBoundary(nowMs, 2) -> lastPcm + pcm
            verifiedBoundary(nowMs, 1) -> pcm.copyOf()
            else -> EMPTY
        }
        lastPcm.fill(0)
        realSteps = 0
        lastHitMs = nowMs
        return true
    }

    companion object {
        /** Build once before opening the mic, through the very same mel and embedding graphs. */
        fun prime(model: WakeFeatures): Silence {
            val stream = WakeStream(model, null, null)
            repeat(FRAMES) { stream.accept(ZEROS, 0L) }
            return Silence(stream.current.mels, stream.current.features)
        }

        const val RATE = 16_000
        const val STEP_MS = 80L
        const val STEP = 1280
        const val OVERLAP = 480
        const val BINS = 32
        const val FRAMES = 16
        const val EMBEDDING = 96
        const val THRESHOLD = 0.992f
        const val COOLDOWN_MS = 1280L
        private const val MIN_PREFIX_STEPS = 5
        private val ZEROS = ShortArray(STEP)
        private val EMPTY = ShortArray(0)
    }
}

/** Stop can race both microphone startup and the main-thread wake callback. Only one can claim the input. */
internal class WakeArm : Closeable {
    @Volatile private var stopped = false
    @Volatile private var owner: WakeInput? = null
    val cancelled get() = stopped
    val active get() = owner != null && !stopped

    @Synchronized fun attach(input: WakeInput): Boolean {
        check(owner == null)
        if (stopped) {
            input.close()
            return false
        }
        owner = input
        return true
    }

    @Synchronized fun take(): WakeInput? {
        stopped = true
        return owner.also { owner = null }
    }

    override fun close() { take()?.close() }
}

/** A cancelled utterance may report completion after a replacement starts. */
internal class WakePlayback {
    @Volatile var currentId: String? = null
        private set
    @Volatile private var quietUntil = 0L

    fun begin(id: String) { currentId = id }

    fun finish(id: String?, nowMs: Long): Boolean {
        if (id == null || id != currentId) return false
        quietUntil = nowMs + 350L
        currentId = null
        return true
    }

    fun blocks(nowMs: Long) = currentId != null || nowMs < quietUntil
}

/** Some recognizers call onReady before every error. Only a completed turn or new attempt resets this. */
internal class RecognitionAttempts {
    private var failures = 0
    fun retry() = ++failures <= 2
    fun reset() { failures = 0 }
}
