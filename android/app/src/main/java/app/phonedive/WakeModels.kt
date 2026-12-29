package app.phonedive

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.Closeable
import java.nio.FloatBuffer
import java.security.MessageDigest

/** Only verified graph bytes can supply a wake score. All sessions are owned by one worker. */
internal class WakeModels private constructor(
    private val env: OrtEnvironment,
    private val mel: OrtSession,
    private val embedding: OrtSession,
    private val classifier: OrtSession,
) : WakeFeatures, Closeable {
    override val silence = WakeStream.prime(this)

    private fun run(session: OrtSession, data: FloatArray, shape: LongArray, expected: LongArray): FloatArray {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape).use { tensor ->
            session.run(mapOf(session.inputNames.single() to tensor)).use { outputs ->
                val out = outputs[0] as OnnxTensor
                check(out.info.type == OnnxJavaType.FLOAT && out.info.shape.contentEquals(expected))
                val buf = out.floatBuffer
                return FloatArray(buf.remaining()).also { samples ->
                    buf.get(samples)
                    check(samples.all { it.isFinite() })
                }
            }
        }
    }

    override fun mel(window: FloatArray) =
        run(mel, window, longArrayOf(1, 1760), longArrayOf(1, 1, 8, 32))

    override fun embed(mels: FloatArray) =
        run(embedding, mels, longArrayOf(1, 76, 32, 1), longArrayOf(1, 1, 1, 96))

    override fun probability(features: FloatArray) =
        run(classifier, features, longArrayOf(1, 16, 96), longArrayOf(1, 1)).single()
            .also { check(it in 0f..1f) }

    override fun close() = closeAll(listOf(classifier, embedding, mel))

    companion object {
        const val CLASSIFIER = "hey_mojo.onnx"
        // Pin the evaluated graph and its calibration metadata together. See android/wakeword/.
        const val CLASSIFIER_SHA256 = "1f291af0d917347ae4e550fd597f2ebdd0181bfa1663fb68522bdaa90f3db112"
        val expectedHashes = mapOf(
            "melspectrogram.onnx" to "ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f",
            "embedding_model.onnx" to "70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f",
            CLASSIFIER to CLASSIFIER_SHA256,
        )

        private fun closeAll(sessions: List<OrtSession>) {
            for (s in sessions) try { s.close() } catch (_: Exception) { /* Release remaining sessions. */ }
        }

        fun load(readAsset: (String) -> ByteArray): WakeModels {
            val env = OrtEnvironment.getEnvironment()
            val sessions = mutableListOf<OrtSession>()
            try {
                return OrtSession.SessionOptions().use { opts ->
                    opts.setIntraOpNumThreads(1)
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    fun load(asset: String, shape: LongArray): OrtSession {
                        val bytes = readAsset(asset)
                        check(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == expectedHashes.getValue(asset))
                        val session = env.createSession(bytes, opts)
                        sessions += session
                        val input = session.inputInfo.values.single().info as TensorInfo
                        val output = session.outputInfo.values.single().info as TensorInfo
                        check(input.type == OnnxJavaType.FLOAT && output.type == OnnxJavaType.FLOAT)
                        check(input.shape.contentEquals(shape))
                        return session
                    }
                    val model = WakeModels(
                        env,
                        load("melspectrogram.onnx", longArrayOf(-1, -1)),
                        load("embedding_model.onnx", longArrayOf(-1, 76, 32, 1)),
                        load(CLASSIFIER, longArrayOf(1, 16, 96)),
                    )
                    val metadata = model.classifier.metadata.customMetadata
                    check(metadata["phrase"] == "Hey Mojo")
                    check(metadata["frame_ms"]?.toLongOrNull() == WakeStream.STEP_MS)
                    check(metadata["silence_frames"]?.toIntOrNull() == WakeStream.FRAMES)
                    check(metadata["threshold"]?.toFloatOrNull() == WakeStream.THRESHOLD)
                    check(metadata["cooldown_ms"]?.toLongOrNull() == WakeStream.COOLDOWN_MS)
                    // Priming exercised both dynamic graphs. Validate a complete probability too.
                    model.probability(model.silence.features)
                    model
                }
            } catch (e: Throwable) {
                closeAll(sessions)
                throw e
            }
        }
    }
}
