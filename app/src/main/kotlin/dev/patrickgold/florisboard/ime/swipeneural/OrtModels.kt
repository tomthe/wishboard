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

/**
 * [spinning] false: worker threads sleep between runs instead of busy-waiting for more work. Spinning
 * makes a run that follows at once start a little faster, but keeps cores awake after every swipe and
 * keystroke (it is ONNX Runtime's default).
 */
private fun sessionOptions(threads: Int, spinning: Boolean): OrtSession.SessionOptions {
    val o = OrtSession.SessionOptions()
    o.setIntraOpNumThreads(threads)
    o.setInterOpNumThreads(1)
    o.addConfigEntry("session.intra_op.allow_spinning", if (spinning) "1" else "0")
    return o
}

private fun floats(t: OnnxTensor): FloatArray {
    val fb = t.floatBuffer
    val out = FloatArray(fb.remaining())
    fb.get(out)
    return out
}

/** encoder.onnx: xy [T, 2] in key units, aspect [1] -> logp [T, 27]. */
class OrtEncoder(private val env: OrtEnvironment, model: ByteArray, threads: Int, spinning: Boolean = false) : EncoderModel {
    private var session = env.createSession(model, sessionOptions(threads, spinning))

    /** Replaces the session by one with other thread settings (same model file); waits for a run in progress. */
    @Synchronized
    fun rebuild(model: ByteArray, threads: Int, spinning: Boolean) {
        val old = session
        session = env.createSession(model, sessionOptions(threads, spinning))
        old.close()
    }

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
 *      position), k / v [layers, B, heads, L, headDim] of the new tokens, and (bundles from v4n on)
 *      last_lp [B, V] (log P of every token as the one after the last position).
 * The context is run once and its keys/values are reused for every candidate word.
 */
class OrtLanguageModel(private val env: OrtEnvironment, model: ByteArray, threads: Int, spinning: Boolean = false) : LanguageModel {
    private var session = env.createSession(model, sessionOptions(threads, spinning))

    /** Replaces the session by one with other thread settings (same model file); waits for a run in progress. */
    @Synchronized
    fun rebuild(model: ByteArray, threads: Int, spinning: Boolean) {
        val old = session
        session = env.createSession(model, sessionOptions(threads, spinning))
        old.close()
    }
    override val maxTokens: Int = 64
    private val layers: Long
    private val heads: Long
    private val headDim: Long
    private val hasNextTokenOutput = session.outputNames.contains("last_lp")

    init {
        val shape = (session.inputInfo["past_k"]!!.info as TensorInfo).shape
        layers = shape[0]
        heads = shape[1]
        headDim = shape[3]
    }

    private class Step(val nextLp: FloatArray, val endLp: FloatArray, val k: FloatArray, val v: FloatArray, val lastLp: FloatArray)

    private fun step(
        ids: LongArray, batch: Int, len: Int, pastK: FloatArray, pastV: FloatArray, past: Int, wantCache: Boolean,
        wantLast: Boolean = false,
    ): Step {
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
                            if (wantLast) floats(res.get("last_lp").get() as OnnxTensor) else EMPTY,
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

    @Synchronized
    override fun start(context: IntArray): LmState? {
        if (!hasNextTokenOutput || context.isEmpty()) return null
        val n = context.size
        // one row: k / v [layers, 1, heads, n, headDim] have the layout of [layers, heads, n, headDim]
        val out = step(LongArray(n) { context[it].toLong() }, 1, n, EMPTY, EMPTY, 0, wantCache = true, wantLast = true)
        return LmState(out.lastLp, out.k, out.v, n)
    }

    @Synchronized
    override fun scoreAfter(state: LmState, words: List<IntArray>): DoubleArray {
        val len = words.maxOf { it.size }
        if (len == 0) return DoubleArray(words.size) { Double.NEGATIVE_INFINITY }
        val ids = LongArray(words.size * len)
        for ((b, w) in words.withIndex()) {
            for (j in w.indices) ids[b * len + j] = w[j].toLong()
        }
        val out = step(ids, words.size, len, state.k, state.v, state.length, false)
        return DoubleArray(words.size) { b ->
            val w = words[b]
            if (w.isEmpty()) return@DoubleArray Double.NEGATIVE_INFINITY
            // first token from the context's own prediction, the others from the row, then the word end
            var lp = state.nextLogProbs[w[0]].toDouble()
            for (j in 0 until w.size - 1) lp += out.nextLp[b * len + j]
            lp + out.endLp[b * len + w.size - 1]
        }
    }

    private companion object {
        val EMPTY = FloatArray(0)
    }
}
