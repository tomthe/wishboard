/*
 * ONNX Runtime wrappers for the two models of the swipe decoder prototype. The ai.onnxruntime Java API is
 * the same on Android and on the desktop JVM, so the unit tests use these classes too.
 */

package dev.patrickgold.florisboard.ime.swipeneural

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.nio.FloatBuffer
import java.nio.LongBuffer

private fun sessionOptions(threads: Int): OrtSession.SessionOptions {
    val o = OrtSession.SessionOptions()
    o.setIntraOpNumThreads(threads)
    o.setInterOpNumThreads(1)
    return o
}

private fun floats(t: OnnxTensor): FloatArray {
    val fb = t.floatBuffer
    val out = FloatArray(fb.remaining())
    fb.get(out)
    return out
}

/** encoder.onnx: xy [T, 2] in key units, aspect [1] -> logp [T, 27]. */
class OrtEncoder(private val env: OrtEnvironment, model: ByteArray, threads: Int) : EncoderModel {
    private val session = env.createSession(model, sessionOptions(threads))

    @Synchronized
    override fun run(xy: FloatArray, frames: Int, aspect: Float): FloatArray {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(xy), longArrayOf(frames.toLong(), 2L)).use { x ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(aspect)), longArrayOf(1L)).use { a ->
                session.run(mapOf("xy" to x, "aspect" to a)).use { res ->
                    return floats(res.get("logp").get() as OnnxTensor)
                }
            }
        }
    }
}

/**
 * lm.onnx: one incremental step of the language model.
 *   ids [B, L], past_k / past_v [layers, heads, P, headDim] (keys and values of earlier tokens, shared by the batch)
 *   -> next_lp [B, L] (log P of the following given token), end_lp [B, L] (log P that a word ends after this
 *      position), k / v [layers, B, heads, L, headDim] of the new tokens.
 * The context is run once and its keys/values are reused for every candidate word.
 */
class OrtLanguageModel(private val env: OrtEnvironment, model: ByteArray, threads: Int) : LanguageModel {
    private val session = env.createSession(model, sessionOptions(threads))
    override val maxTokens: Int = 64
    private val layers: Long
    private val heads: Long
    private val headDim: Long

    init {
        val shape = (session.inputInfo["past_k"]!!.info as TensorInfo).shape
        layers = shape[0]
        heads = shape[1]
        headDim = shape[3]
    }

    private class Step(val nextLp: FloatArray, val endLp: FloatArray, val k: FloatArray, val v: FloatArray)

    private fun step(ids: LongArray, batch: Int, len: Int, pastK: FloatArray, pastV: FloatArray, past: Int, wantCache: Boolean): Step {
        val pastShape = longArrayOf(layers, heads, past.toLong(), headDim)
        OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(batch.toLong(), len.toLong())).use { x ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(pastK), pastShape).use { pk ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(pastV), pastShape).use { pv ->
                    session.run(mapOf("ids" to x, "past_k" to pk, "past_v" to pv)).use { res ->
                        return Step(
                            floats(res.get("next_lp").get() as OnnxTensor),
                            floats(res.get("end_lp").get() as OnnxTensor),
                            if (wantCache) floats(res.get("k").get() as OnnxTensor) else EMPTY,
                            if (wantCache) floats(res.get("v").get() as OnnxTensor) else EMPTY,
                        )
                    }
                }
            }
        }
    }

    @Synchronized
    override fun scoreWords(context: IntArray, words: List<IntArray>): DoubleArray {
        // context except its last token: run once, keep keys/values ([layers, 1, heads, P, headDim] has the layout of [layers, heads, P, headDim])
        val past = context.size - 1
        var pastK = EMPTY
        var pastV = EMPTY
        if (past > 0) {
            val pre = step(LongArray(past) { context[it].toLong() }, 1, past, EMPTY, EMPTY, 0, true)
            pastK = pre.k
            pastV = pre.v
        }
        // every candidate as [last context token, word tokens...]
        val len = 1 + words.maxOf { it.size }
        val ids = LongArray(words.size * len)
        for ((b, w) in words.withIndex()) {
            ids[b * len] = context[context.size - 1].toLong()
            for (j in w.indices) ids[b * len + 1 + j] = w[j].toLong()
        }
        val out = step(ids, words.size, len, pastK, pastV, past, false)
        return DoubleArray(words.size) { b ->
            val n = words[b].size
            var lp = 0.0
            for (j in 0 until n) lp += out.nextLp[b * len + j]
            lp + out.endLp[b * len + n]
        }
    }

    private companion object {
        val EMPTY = FloatArray(0)
    }
}
