package com.haise.jiyu.translate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.random.Random

/**
 * Ověřuje číslování pozic proti skutečným modelům: krok dekodéru s BOS na prvním místě cache musí dát stejné
 * logity jako `decoder_init`, který dělá totéž s pozicí zadrátovanou v grafu.
 */
class MangaOcrPositionTest {

    private val env = OrtEnvironment.getEnvironment()

    private fun session(name: String): OrtSession {
        val candidates = listOf(
            File("src/main/assets/models", name),
            File("app/src/main/assets/models", name),
            File(System.getProperty("user.home"), ".cache/jiyu-test-models/$name"),
        )
        val file = candidates.firstOrNull { it.isFile && it.length() > 1_000_000 }
        assumeTrue("$name not found locally (neither assets nor ~/.cache/jiyu-test-models)", file != null)
        return env.createSession(file!!.absolutePath, OrtSession.SessionOptions())
    }

    private fun floats(data: FloatArray, vararg shape: Long) = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)

    private fun long(value: Long) = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(value)), longArrayOf(1, 1))

    private fun OrtSession.Result.floats(name: String): FloatArray {
        val buffer = (get(name).get() as OnnxTensor).floatBuffer
        return FloatArray(buffer.remaining()).also { buffer.get(it) }
    }

    @Test
    fun `first decoder step matches decoder init`() {
        val random = Random(1)
        val hidden = floats(FloatArray(196 * 256) { random.nextFloat() - 0.5f }, 1, 196, 256)
        val bos = long(2)
        session("manga_ocr_decoder_init.onnx").use { init ->
            session("manga_ocr_decoder_step.onnx").use { step ->
                init.run(mapOf("encoder_hidden_states" to hidden, "input_ids" to bos)).use { first ->
                    val emptyCache = FloatArray(4 * 4 * 256 * 64)
                    val inputs = mapOf(
                        "encoder_hidden_states" to hidden,
                        "input_ids" to bos,
                        "position_ids" to long(mangaOcrPositionId(slot = 0)),
                        "self_k_cache" to floats(emptyCache, 4, 1, 4, 256, 64),
                        "self_v_cache" to floats(emptyCache, 4, 1, 4, 256, 64),
                        "cross_k_cache" to floats(first.floats("cross_k"), 4, 1, 4, 196, 64),
                        "cross_v_cache" to floats(first.floats("cross_v"), 4, 1, 4, 196, 64),
                    ).filterKeys { it in step.inputNames }
                    step.run(inputs).use { second ->
                        assertArrayEquals(first.floats("logits"), second.floats("logits"), 0.01f)
                        assertArrayEquals(first.floats("self_k"), second.floats("self_k_slice"), 0.01f)
                    }
                }
            }
        }
    }
}
