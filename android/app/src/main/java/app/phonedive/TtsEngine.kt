package app.phonedive

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Natural Arabic & English Voice Output Engine:
 * - "off": Quiet text-card mode (like Skydive's silent execution).
 * - "gemini_tts": Studio-quality `gemini-3.8-flash-tts` (Free AI Studio tier, native Arabic + English PCM).
 * - "system": Android TextToSpeech, with support for selecting an installed offline neural engine
 *   such as Sherpa-ONNX Jordanian Arabic (`vits-piper-ar_JO-kareem-medium`).
 */
class TtsEngine(private val context: Context, private val prefs: Prefs) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private var sysTts: TextToSpeech? = null
    private var sysReady = false
    private var activeEnginePkg: String = ""
    private var playJob: Job? = null
    private var activeTrack: AudioTrack? = null

    private val playback = WakePlayback()
    private val currentId get() = playback.currentId
    val speaking get() = currentId != null
    val playbackActive get() = playback.blocks(SystemClock.elapsedRealtime())
    private var onDone: (() -> Unit)? = null

    init { initSystemTts() }

    fun initSystemTts() {
        val pkg = prefs.ttsEnginePkg.trim()
        if (sysTts != null && pkg == activeEnginePkg) return
        runCatching { sysTts?.shutdown() }
        sysReady = false
        activeEnginePkg = pkg
        val listener = TextToSpeech.OnInitListener { status ->
            sysReady = status == TextToSpeech.SUCCESS
            if (sysReady) sysTts?.setSpeechRate(1.08f)
        }
        sysTts = if (pkg.isNotEmpty()) TextToSpeech(context, listener, pkg) else TextToSpeech(context, listener)
        sysTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { finish(id) }
            @Deprecated("Deprecated in Java") override fun onError(id: String?) { finish(id) }
            override fun onStop(id: String?, interrupted: Boolean) { finish(id) }
        })
    }

    /** Lists all installed Android TTS engines (including Sherpa-ONNX offline Jordanian Arabic if installed). */
    fun installedEngines(): List<Pair<String, String>> =
        runCatching { sysTts?.engines?.map { it.name to it.label }.orEmpty() }.getOrDefault(emptyList())

    /** Speaks a brief offline system voice cue (0ms, no network) for safety confirmation prompts. */
    fun speakCue(text: String, after: (() -> Unit)? = null) {
        if (text.isBlank()) {
            after?.invoke()
            return
        }
        speakSystem(text, begin(after))
    }

    private fun begin(after: (() -> Unit)?): String {
        stop()
        val id = "u" + System.nanoTime()
        playback.begin(id)
        onDone = after
        return id
    }

    fun speak(text: String, force: Boolean = false, after: (() -> Unit)? = null) {
        val mode = prefs.ttsMode
        if ((!force && mode == "off") || text.isBlank()) {
            after?.invoke()
            return
        }
        val id = begin(after)
        val useGemini = (mode == "gemini_tts" || (force && prefs.geminiKey != null)) && !prefs.geminiKey.isNullOrBlank()
        if (useGemini) {
            playJob = scope.launch {
                val ok = speakGemini(text, id)
                if (!ok) main.post { speakSystem(text, id) } else finish(id)
            }
        } else {
            main.post { speakSystem(text, id) }
        }
    }

    @Synchronized fun stop() {
        playback.finish(currentId, SystemClock.elapsedRealtime())
        playJob?.cancel(); playJob = null
        runCatching { activeTrack?.stop() }
        runCatching { sysTts?.stop() }
        onDone = null
    }

    fun release() {
        stop()
        runCatching { sysTts?.shutdown() }; sysTts = null
        scope.cancel()
    }

    private fun finish(id: String?) {
        main.post {
            // A late completion/cancellation for an old utterance cannot clear a newer guard.
            if (!playback.finish(id, SystemClock.elapsedRealtime())) return@post
            val cb = onDone; onDone = null
            cb?.invoke()
        }
    }

    private fun speakSystem(text: String, id: String) {
        if (id != currentId) return
        initSystemTts()
        val eng = sysTts
        if (eng == null || !sysReady) { finish(id); return }
        eng.language = if (prefs.languageMode != VoiceLanguages.AUTO_CODE) {
            Locale.forLanguageTag(VoiceLanguages.bcp47Locale(prefs.languageMode))
        } else if (Words.hasArabic(text)) {
            Locale.forLanguageTag("ar-JO")
        } else {
            Locale.US
        }
        if (eng.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.ERROR) finish(id)
    }

    /** Calls `gemini-3.8-flash-tts` over pooled OkHttp and plays raw 24kHz PCM directly on AudioTrack. */
    private suspend fun speakGemini(text: String, id: String): Boolean {
        val key = prefs.geminiKey ?: return false
        val model = prefs.geminiTtsModel
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject()
                    .put("voiceConfig", JSONObject()
                        .put("prebuiltVoiceConfig", JSONObject().put("voiceName", prefs.geminiVoice)))))
            .toString()

        val req = Request.Builder()
            .url(url)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        return runCatching {
            Http.cloud.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return false
                val raw = res.body?.string() ?: return false
                val parts = JSONObject(raw).getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts")
                val inline = parts.getJSONObject(0).getJSONObject("inlineData")
                val pcm = Base64.decode(inline.getString("data"), Base64.DEFAULT)
                playPcm24k(pcm, id)
                true
            }
        }.getOrDefault(false)
    }

    private suspend fun playPcm24k(pcm: ByteArray, id: String) {
        if (id != currentId) return
        // Strip 44-byte WAV header if present.
        val offset = if (pcm.size > 44 && pcm[0] == 'R'.code.toByte() && pcm[1] == 'I'.code.toByte()) 44 else 0
        val len = pcm.size - offset
        if (len <= 0) return
        val rate = 24000
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build())
            .setBufferSizeInBytes(maxOf(minBuf, len))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.write(pcm, offset, len)
            synchronized(this) {
                if (id != currentId) return
                activeTrack = track
                track.play()
            }
            val ms = (len * 1000L) / (rate * 2L) + 120L
            delay(ms.coerceAtMost(30_000L))
        } finally {
            synchronized(this) {
                if (activeTrack === track) activeTrack = null
                track.release()
            }
        }
    }
}
