package com.haise.jiyu.translate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.haise.jiyu.util.report
import java.nio.FloatBuffer

/**
 * Vrácení paměti ONNX Runtime systému.
 *
 * XNNPACK má jeden zásobník paměti pro celý proces (statická proměnná v ORT 1.22,
 * `xnnpack_init.cc`), který se jen zvětšuje a zavření session ho nezmenší - po přeložené kapitole
 * v něm zůstávalo přes 1 GB (měřeno na telefonu). ORT ho umí zmenšit jen na konci inference
 * s volbou `memory.enable_memory_arena_shrinkage`, proto se spustí nejmenší možný model:
 * jediný uzel Identity nad jedním číslem.
 */
internal object OnnxArena {

    private const val SHRINK_OPTION = "memory.enable_memory_arena_shrinkage"

    /** Uvolní nepoužité bloky zásobníku. Paměť právě běžících modelů zůstává nedotčená. */
    fun shrink() {
        runCatching { runIdentityWithShrink() }.onFailure { it.report("translate:onnxArena:shrink") }
    }

    internal fun runIdentityWithShrink(): Float {
        val env = OrtEnvironment.getEnvironment()
        return OrtSession.SessionOptions().withXnnpackIfAvailable().use { options ->
            env.createSession(identityModel, options).use { session ->
                OrtSession.RunOptions().use { run ->
                    run.addRunConfigEntry(SHRINK_OPTION, "cpu:0")
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(1f)), longArrayOf(1)).use { input ->
                        session.run(mapOf("x" to input), run).use { (it[0] as OnnxTensor).floatBuffer.get(0) }
                    }
                }
            }
        }
    }

    /** ONNX model `y = Identity(x)`, float[1], opset 13 - ručně složený protobuf, ať nepřibývá soubor. */
    private val identityModel: ByteArray by lazy {
        fun field(number: Int, payload: ByteArray) = byteArrayOf((number shl 3 or 2).toByte(), payload.size.toByte()) + payload
        fun field(number: Int, text: String) = field(number, text.toByteArray())
        fun field(number: Int, value: Int) = byteArrayOf((number shl 3).toByte(), value.toByte())

        val shape = field(1, field(1, 1)) // dim { dim_value: 1 }
        val type = field(1, field(1, 1) + field(2, shape)) // tensor_type { elem_type: FLOAT, shape }
        fun value(name: String) = field(1, name) + field(2, type)
        val node = field(1, "x") + field(2, "y") + field(4, "Identity")
        val graph = field(1, node) + field(2, "g") + field(11, value("x")) + field(12, value("y"))
        field(1, 8) + field(8, field(2, 13)) + field(7, graph) // ir_version, opset_import, graph
    }
}
