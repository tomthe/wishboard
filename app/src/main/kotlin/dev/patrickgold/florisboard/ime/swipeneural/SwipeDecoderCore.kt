/*
 * Swipe decoder prototype: plain Kotlin port of the Python reference pipeline
 * (swipedec/layouts.py, swipedec/lexicon.py, swipedec/lm.py, scripts/prep_own.py, scripts/eval_context.py).
 * No Android imports in this file, so it runs unchanged in JVM unit tests.
 */

package dev.patrickgold.florisboard.ime.swipeneural

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min

/** Visible rectangle of one letter key, in the same pixel space as the touch points. */
class KeyRect(val label: String, val x: Float, val y: Float, val w: Float, val h: Float)

/** One raw touch sample: pixel position and time in ms (any origin). */
class TouchPoint(val x: Float, val y: Float, val t: Long)

class Candidate(val word: String, val ctc: Double, val lm: Double, val score: Double)

class DecodeResult(
    val candidates: List<Candidate>,
    val frames: Int,
    val shortlist: Int,
    val encoderMs: Double,
    val searchMs: Double,
    val lmMs: Double,
)

// ------------------------------------------------------------------------------------------------ geometry

/** Pixel -> key-unit mapping derived from the live letter-key rectangles (scripts/prep_own.py, Geometry). */
class KeyGeometry private constructor(
    val layout: String,
    private val x0: Double,
    private val y0: Double,
    private val pitchX: Double,
    private val pitchY: Double,
) {
    val aspect: Float get() = (pitchX / pitchY).toFloat()

    fun unitX(px: Double): Double = (px - x0) / pitchX
    fun unitY(py: Double): Double = (py - y0) / pitchY

    companion object {
        private val ROW_SETS = listOf(
            "qwertz" to listOf("qwertzuiop", "asdfghjkl", "yxcvbnm"),
            "qwerty" to listOf("qwertyuiop", "asdfghjkl", "zxcvbnm"),
        )

        /** Null if the keys are not a plain QWERTZ/QWERTY letter block. */
        fun from(keys: List<KeyRect>): KeyGeometry? {
            val byLabel = HashMap<String, KeyRect>()
            for (k in keys) {
                val label = k.label.lowercase(Locale.ROOT)
                if (label.length == 1 && label[0].isLetter()) byLabel[label] = k
            }
            for ((name, rows) in ROW_SETS) {
                if (!rows.all { row -> row.all { byLabel.containsKey(it.toString()) } }) continue
                val ordered = rows.all { row ->
                    var ok = true
                    for (i in 1 until row.length) {
                        if (byLabel[row[i].toString()]!!.x < byLabel[row[i - 1].toString()]!!.x) ok = false
                    }
                    ok
                }
                if (!ordered) continue
                fun cx(ch: Char): Double = byLabel[ch.toString()]!!.let { it.x.toDouble() + it.w.toDouble() / 2 }
                fun cy(ch: Char): Double = byLabel[ch.toString()]!!.let { it.y.toDouble() + it.h.toDouble() / 2 }
                val top = rows[0]
                val pitchX = (cx(top[top.length - 1]) - cx(top[0])) / (top.length - 1)
                val pitchY = (cy(rows[2][0]) - cy(rows[0][0])) / 2
                if (pitchX <= 0.0 || pitchY <= 0.0) return null
                return KeyGeometry(name, cx(top[0]) - 0.5 * pitchX, cy(rows[0][0]) - 0.5 * pitchY, pitchX, pitchY)
            }
            return null
        }
    }
}

object Trace {
    const val RATE_HZ = 60.0
    const val T_MAX = 256

    /** Key units, resampled to a fixed rate. Returns [x0, y0, x1, y1, ...] (scripts/prep_own.py, resample). */
    fun resample(points: List<TouchPoint>, g: KeyGeometry): FloatArray {
        val m = points.size
        val t = DoubleArray(m)
        val xs = DoubleArray(m)
        val ys = DoubleArray(m)
        val t0 = points[0].t
        var running = 0.0
        for (i in 0 until m) {
            running = max(running, (points[i].t - t0).toDouble())   // timestamps must not go backwards
            t[i] = running
            xs[i] = g.unitX(points[i].x.toDouble())
            ys[i] = g.unitY(points[i].y.toDouble())
        }
        val dur = t[m - 1]
        val n = if (dur <= 0.0) 2 else min(T_MAX, max(2, Math.rint(dur * RATE_HZ / 1000.0).toInt() + 1))
        val out = FloatArray(n * 2)
        for (i in 0 until n) {
            val q = if (i == n - 1) dur else i * (dur / (n - 1))
            out[2 * i] = interp(q, t, xs).toFloat()
            out[2 * i + 1] = interp(q, t, ys).toFloat()
        }
        return out
    }

    /** numpy.interp for non-decreasing xp. */
    private fun interp(x: Double, xp: DoubleArray, fp: DoubleArray): Double {
        val last = xp.size - 1
        if (x <= xp[0]) {
            // numpy returns fp of the last sample that shares the first timestamp
            var j = 0
            while (j < last && xp[j + 1] <= x) j++
            return fp[j]
        }
        if (x >= xp[last]) return fp[last]
        var lo = 0
        var hi = last
        while (hi - lo > 1) {          // largest lo with xp[lo] <= x
            val mid = (lo + hi) ushr 1
            if (xp[mid] <= x) lo = mid else hi = mid
        }
        if (xp[lo] == x) return fp[lo]
        val slope = (fp[lo + 1] - fp[lo]) / (xp[lo + 1] - xp[lo])
        return slope * (x - xp[lo]) + fp[lo]
    }
}

// ------------------------------------------------------------------------------------------------ key folding

object KeyFold {
    private const val SLOT_LETTERS = "abcdefghijklmnopqrstuvwxyz"

    /** Letters a finger has to visit on a 26-key layout, or null (swipedec/layouts.py, fold). */
    fun fold(word: String): String? {
        val w = Normalizer.normalize(word.lowercase(Locale.ROOT).replace("ß", "s"), Normalizer.Form.NFKD)
        val sb = StringBuilder()
        var i = 0
        while (i < w.length) {
            val cp = w.codePointAt(i)
            i += Character.charCount(cp)
            if (cp >= 'a'.code && cp <= 'z'.code) {
                sb.append(cp.toChar())
                continue
            }
            when (Character.getType(cp).toByte()) {
                Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK,
                Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
                Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
                Character.OTHER_PUNCTUATION, Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL,
                Character.MODIFIER_SYMBOL, Character.OTHER_SYMBOL -> { /* no key */ }
                else -> return null
            }
        }
        return sb.toString()
    }

    /** Key slots (1..26, named after the QWERTY letter on that key), adjacent repeats collapsed. */
    fun keySequence(word: String, layout: String): IntArray? {
        val f = fold(word) ?: return null
        if (f.isEmpty()) return null
        val out = ArrayList<Int>(f.length)
        for (ch in f) {
            val c = if (layout == "qwertz") (if (ch == 'y') 'z' else if (ch == 'z') 'y' else ch) else ch
            val slot = SLOT_LETTERS.indexOf(c) + 1
            if (out.isEmpty() || out[out.size - 1] != slot) out.add(slot)
        }
        return out.toIntArray()
    }
}

// ------------------------------------------------------------------------------------------------ lexicon + search

class LexiconHit(val word: String, val ctc: Double, val logFreq: Double)

/**
 * Word list as a trie over key sequences (file written by scripts/export_neural.py). Nodes are numbered
 * breadth-first: the children of node i are the nodes firstChild[i] until firstChild[i + 1].
 *
 * Version 2 files also hold compound parts (swipedec/lexicon.py): modifier forms ("flaschen", "arbeits")
 * that are trie nodes of their own, and for every word its log probability as a compound head. The search
 * may then continue after a modifier at the root and build words that are not in the list
 * ("flaschen" + "pfand"), always ending in a known head.
 */
class LexiconTrie private constructor(
    private val nodeKey: ByteArray,
    private val firstChild: IntArray,
    private val wordNode: IntArray,
    private val wordLogFreq: FloatArray,
    private val wordOffset: IntArray,
    private val blob: ByteArray,
    private val wordHeadLp: FloatArray?,
    private val modNode: IntArray,
    private val modLp: FloatArray,
    private val modOffset: IntArray,
    private val modBlob: ByteArray,
) {
    val nodeCount: Int get() = nodeKey.size
    val wordCount: Int get() = wordNode.size
    val hasCompounds: Boolean get() = modNode.isNotEmpty() && wordHeadLp != null

    var compoundBeam = 200
    var compoundPruneWeight = 0.5
    var compoundMaxParts = 3
    var compoundPenalty = 0.0

    /**
     * Extend a prefix by a key (or jump into a compound part with it) only in frames where that key's log
     * probability is at least this. Most keys are near zero in any frame, so this skips most of the work.
     * Python reference: swipedec/lexicon.py, emit_prune (off there by default).
     * -12 changes nothing on the cross-validated real German swipes (top-1 90.90% as without) and halves the
     * search time; -10 is 3.4x faster but loses 0.1 points (long words), -8 loses 0.4 (runs/sw/results.tsv).
     */
    var emitPrune = -12f

    // per-node scratch for merging hypotheses that reach the same node in one frame
    private val slotOf = IntArray(nodeKey.size)
    private val stampOf = IntArray(nodeKey.size)
    private var stamp = 0

    /** Best modifier log probability per node (NEG: no modifier ends here) and the first entry in the mod table. */
    private val nodeModLp = DoubleArray(nodeKey.size) { NEG }
    private val nodeModFirst = IntArray(nodeKey.size) { -1 }

    /** Where a further part may start after a part that ended on key k: node and the key it emits. */
    private val jumpNodes = arrayOfNulls<IntArray>(27)
    private val jumpKeys = arrayOfNulls<IntArray>(27)

    init {
        for (i in modNode.indices.reversed()) {      // sorted by node, best first: keep the first entry of each node
            nodeModLp[modNode[i]] = modLp[i].toDouble()
            nodeModFirst[modNode[i]] = i
        }
        // any other key c from the root, or, if the next part starts with k itself (Schiff+fahrt: the doubled
        // key is swiped once), its second key c
        for (k in 1 until 27) {
            val nodes = ArrayList<Int>()
            val keys = ArrayList<Int>()
            val rootK = child(0, k)
            for (c in 1 until 27) {
                if (c == k) continue
                val rc = child(0, c)
                if (rc >= 0) { nodes.add(rc); keys.add(c) }
                if (rootK >= 0) {
                    val kc = child(rootK, c)
                    if (kc >= 0) { nodes.add(kc); keys.add(c) }
                }
            }
            jumpNodes[k] = nodes.toIntArray()
            jumpKeys[k] = keys.toIntArray()
        }
    }

    private fun child(node: Int, key: Int): Int {
        for (c in firstChild[node] until firstChild[node + 1]) {
            if (nodeKey[c].toInt() == key) return c
        }
        return -1
    }

    /**
     * log(e^a + e^b) = max + ln(1 + e^-|a-b|), the second term from a table with linear interpolation
     * (|error| < 1e-5; exp and ln1p per call made up a large part of the search time).
     */
    private fun logAddExp(a: Double, b: Double): Double {
        if (a == NEG) return b          // exact: exp(-huge) is 0
        if (b == NEG) return a
        val d: Double
        val m: Double
        if (a >= b) { m = a; d = a - b } else { m = b; d = b - a }
        if (d >= LSE_MAX) return m      // ln(1 + e^-20) < 2.1e-9
        val x = d * LSE_STEPS
        val i = x.toInt()
        val lo = LSE_TABLE[i]
        return m + lo + (x - i) * (LSE_TABLE[i + 1] - lo)
    }

    // compound history: a chain of completed modifier nodes; entry 0 is "no modifier yet".
    // Primitive arrays reused across calls (no boxing, no garbage per swipe).
    private var hPrev = IntArray(64)
    private var hNode = IntArray(64)
    private var hDepth = IntArray(64)
    private var hPrior = DoubleArray(64)
    private var hCount = 0

    // (history, modifier node) -> history entry: open addressing, entries valid for one decode call (hiStampNow)
    private var hiKey = LongArray(1 shl 10)
    private var hiVal = IntArray(1 shl 10)
    private var hiStamp = IntArray(1 shl 10)
    private var hiStampNow = 0
    private var hiUsed = 0

    private fun hiSlot(key: Long): Int {
        val mask = hiKey.size - 1
        var i = ((key * -7046029254386353131L) ushr 40).toInt() and mask
        while (hiStamp[i] == hiStampNow && hiKey[i] != key) i = (i + 1) and mask
        return i
    }

    /** The history entry for history [h] followed by the modifier ending at [node]; created on first use. */
    private fun history(h: Int, node: Int): Int {
        val key = h.toLong() * nodeKey.size + node
        val slot = hiSlot(key)
        if (hiStamp[slot] == hiStampNow) return hiVal[slot]
        if (hCount == hPrev.size) {
            val cap = hCount * 2
            hPrev = hPrev.copyOf(cap); hNode = hNode.copyOf(cap); hDepth = hDepth.copyOf(cap); hPrior = hPrior.copyOf(cap)
        }
        val nh = hCount++
        hPrev[nh] = h; hNode[nh] = node; hDepth[nh] = hDepth[h] + 1
        hPrior[nh] = hPrior[h] + nodeModLp[node] + compoundPenalty
        hiKey[slot] = key; hiVal[slot] = nh; hiStamp[slot] = hiStampNow
        if (++hiUsed * 2 > hiKey.size) {
            val oldKey = hiKey
            val oldVal = hiVal
            val oldStamp = hiStamp
            hiKey = LongArray(oldKey.size * 2); hiVal = IntArray(oldKey.size * 2); hiStamp = IntArray(oldKey.size * 2)
            for (j in oldKey.indices) {
                if (oldStamp[j] != hiStampNow) continue
                val f = hiSlot(oldKey[j])
                hiKey[f] = oldKey[j]; hiVal[f] = oldVal[j]; hiStamp[f] = hiStampNow
            }
        }
        return nh
    }

    // the beam carried from one frame to the next, reused across frames and calls
    private var bNodes = IntArray(512)
    private var bHists = IntArray(512)
    private var bPb = DoubleArray(512)
    private var bPnb = DoubleArray(512)

    private fun ensureBeam(n: Int) {
        if (bNodes.size >= n) return
        bNodes = IntArray(n); bHists = IntArray(n); bPb = DoubleArray(n); bPnb = DoubleArray(n)
    }

    // pruning scratch: a score per candidate, and a copy of the scores of one kind for the selection
    private var selScore = DoubleArray(1024)
    private var selTmp = DoubleArray(1024)

    // candidate buffers for one frame
    private var cNodes = IntArray(256)
    private var cHist = IntArray(256)
    private var cPb = DoubleArray(256)
    private var cPnb = DoubleArray(256)
    private var cN = 0

    // (history, node) -> candidate slot for compound hypotheses: open addressing, entries valid for one frame (stamp)
    private var tabKey = LongArray(1 shl 14)
    private var tabVal = IntArray(1 shl 14)
    private var tabStamp = IntArray(1 shl 14)
    private var tabUsed = 0

    private fun tabFind(key: Long): Int {
        val mask = tabKey.size - 1
        var i = ((key * -7046029254386353131L) ushr 40).toInt() and mask
        while (tabStamp[i] == stamp) {
            if (tabKey[i] == key) return i
            i = (i + 1) and mask
        }
        return i.inv()       // free slot, encoded as negative
    }

    private fun tabGrow() {
        val oldKey = tabKey
        val oldVal = tabVal
        val oldStamp = tabStamp
        tabKey = LongArray(oldKey.size * 2)
        tabVal = IntArray(oldKey.size * 2)
        tabStamp = IntArray(oldKey.size * 2)
        for (j in oldKey.indices) {
            if (oldStamp[j] != stamp) continue
            val f = tabFind(oldKey[j]).inv()
            tabKey[f] = oldKey[j]; tabVal[f] = oldVal[j]; tabStamp[f] = stamp
        }
    }

    private fun addCandidate(node: Int, hist: Int, pbv: Double, pnbv: Double) {
        if (hist == 0) {
            if (stampOf[node] == stamp) {
                val i = slotOf[node]
                cPb[i] = logAddExp(cPb[i], pbv)
                cPnb[i] = logAddExp(cPnb[i], pnbv)
                return
            }
            stampOf[node] = stamp
            slotOf[node] = cN
        } else {
            val key = hist.toLong() * nodeKey.size + node
            val f = tabFind(key)
            if (f >= 0) {
                val i = tabVal[f]
                cPb[i] = logAddExp(cPb[i], pbv)
                cPnb[i] = logAddExp(cPnb[i], pnbv)
                return
            }
            val free = f.inv()
            tabKey[free] = key; tabVal[free] = cN; tabStamp[free] = stamp
            if (++tabUsed * 2 > tabKey.size) tabGrow()
        }
        if (cN == cNodes.size) {
            val cap = cNodes.size * 2
            cNodes = cNodes.copyOf(cap)
            cHist = cHist.copyOf(cap)
            cPb = cPb.copyOf(cap)
            cPnb = cPnb.copyOf(cap)
        }
        cNodes[cN] = node
        cHist[cN] = hist
        cPb[cN] = logAddExp(NEG, pbv)
        cPnb[cN] = logAddExp(NEG, pnbv)
        cN++
    }

    /** The k-th largest of the first [size] values (quickselect; reorders a). */
    private fun kthLargest(a: DoubleArray, size: Int, k: Int): Double {
        var lo = 0
        var hi = size - 1
        val target = size - k          // index in ascending order
        while (lo < hi) {
            val pivot = a[(lo + hi) ushr 1]
            var i = lo
            var j = hi
            while (i <= j) {
                while (a[i] < pivot) i++
                while (a[j] > pivot) j--
                if (i <= j) {
                    val tmp = a[i]; a[i] = a[j]; a[j] = tmp
                    i++; j--
                }
            }
            if (target <= j) hi = j else if (target >= i) lo = i else break
        }
        return a[target]
    }

    private fun keepCandidate(i: Int, at: Int) {
        bNodes[at] = cNodes[i]; bHists[at] = cHist[i]; bPb[at] = cPb[i]; bPnb[at] = cPnb[i]
    }

    /**
     * Appends to the beam (from position [at]) the [k] best by selScore of the [m] candidates that are plain
     * ([plain]) or compound hypotheses, in candidate order; ties at the threshold fill the remaining places in
     * order. Returns the new beam size.
     */
    private fun selectTop(n: Int, m: Int, k: Int, plain: Boolean, at: Int): Int {
        var out = at
        if (m <= k) {
            for (i in 0 until n) if ((cHist[i] == 0) == plain) keepCandidate(i, out++)
            return out
        }
        var j = 0
        for (i in 0 until n) if ((cHist[i] == 0) == plain) selTmp[j++] = selScore[i]
        val threshold = kthLargest(selTmp, m, k)
        var taken = 0
        for (i in 0 until n) {
            if ((cHist[i] == 0) == plain && selScore[i] > threshold) { keepCandidate(i, out++); taken++ }
        }
        for (i in 0 until n) {
            if (taken >= k) break
            if ((cHist[i] == 0) == plain && selScore[i] == threshold) { keepCandidate(i, out++); taken++ }
        }
        return out
    }

    /**
     * CTC prefix beam search restricted to the trie (swipedec/lexicon.py, decode).
     * logp holds T rows of 27 log-probabilities (blank first). With compounds, words built from parts come
     * back with their compound prior as logFreq, in lower case (the shortlist adds the capitalised form).
     */
    @Synchronized
    fun decode(logp: FloatArray, frames: Int, beam: Int, compounds: Boolean = hasCompounds): List<LexiconHit> {
        val useComp = compounds && hasCompounds
        hiStampNow++
        hiUsed = 0
        hCount = 1
        hPrev[0] = 0; hNode[0] = 0; hDepth[0] = 0; hPrior[0] = 0.0
        ensureBeam(beam + compoundBeam)
        bNodes[0] = 0; bHists[0] = 0; bPb[0] = 0.0; bPnb[0] = NEG
        var count = 1
        for (t in 0 until frames) {
            val base = t * 27
            stamp++
            cN = 0
            tabUsed = 0
            for (s in 0 until count) {
                val node = bNodes[s]
                val h = bHists[s]
                val tot = logAddExp(bPb[s], bPnb[s])
                // stay on this prefix: emit blank, or repeat its last key
                addCandidate(node, h, tot + logp[base], bPnb[s] + logp[base + nodeKey[node]])
                // extend by one key
                for (child in firstChild[node] until firstChild[node + 1]) {
                    val lp = logp[base + nodeKey[child]]
                    if (lp < emitPrune) continue
                    addCandidate(child, h, NEG, tot + lp)
                }
                // a modifier ends here: the next part starts from the root
                if (useComp && nodeModLp[node] > -1e20 && hDepth[h] < compoundMaxParts - 1) {
                    val nh = history(h, node)
                    val k = nodeKey[node].toInt()
                    val jn = jumpNodes[k]!!
                    val jk = jumpKeys[k]!!
                    for (j in jn.indices) {
                        val lp = logp[base + jk[j]]
                        if (lp < emitPrune) continue
                        addCandidate(jn[j], nh, NEG, tot + lp)
                    }
                }
            }
            // prune: the best `beam` plain hypotheses, and the best `compoundBeam` compound ones (by score plus
            // a share of their compound prior); the beam arrays are free to overwrite now
            val n = cN
            if (n > beam) {
                if (selScore.size < n) {
                    selScore = DoubleArray(n * 2)
                    selTmp = DoubleArray(n * 2)
                }
                var nPlain = 0
                for (i in 0 until n) {
                    selScore[i] = logAddExp(cPb[i], cPnb[i])
                    if (cHist[i] == 0) nPlain++
                }
                count = selectTop(n, nPlain, beam, true, 0)
                if (useComp && nPlain < n) {
                    for (i in 0 until n) if (cHist[i] != 0) selScore[i] += compoundPruneWeight * hPrior[cHist[i]]
                    count = selectTop(n, n - nPlain, compoundBeam, false, count)
                }
            } else {
                ensureBeam(n)
                for (i in 0 until n) keepCandidate(i, i)
                count = n
            }
        }
        val out = ArrayList<LexiconHit>()
        for (s in 0 until count) {
            val node = bNodes[s]
            var lo = 0
            var hi = wordNode.size
            while (lo < hi) {               // first word entry of this node
                val mid = (lo + hi) ushr 1
                if (wordNode[mid] < node) lo = mid + 1 else hi = mid
            }
            if (lo >= wordNode.size || wordNode[lo] != node) continue
            val tot = logAddExp(bPb[s], bPnb[s])
            var h = bHists[s]
            if (h == 0) {
                var i = lo
                while (i < wordNode.size && wordNode[i] == node) {
                    out.add(LexiconHit(wordAt(i), tot, wordLogFreq[i].toDouble()))
                    i++
                }
                continue
            }
            val prior = hPrior[h]
            // modifier spellings per part, first part first; a node can hold two spellings (bruder/brüder)
            val chain = ArrayList<List<String>>()
            while (h != 0) {
                val m = hNode[h]
                val spellings = ArrayList<String>(2)
                var j = nodeModFirst[m]
                while (j < modNode.size && modNode[j] == m && spellings.size < 2) {
                    spellings.add(String(modBlob, modOffset[j], modOffset[j + 1] - modOffset[j], Charsets.UTF_8))
                    j++
                }
                chain.add(0, spellings)
                h = hPrev[h]
            }
            val combos = ArrayList<String>()
            fun expand(part: Int, prefix: String) {
                if (combos.size >= 4) return
                if (part == chain.size) { combos.add(prefix); return }
                for (m in chain[part]) expand(part + 1, prefix + m)
            }
            expand(0, "")
            val seen = HashSet<String>()
            var i = lo
            while (i < wordNode.size && wordNode[i] == node) {
                val hl = wordHeadLp!![i]
                if (!hl.isNaN()) {
                    val head = wordAt(i).lowercase(Locale.ROOT)
                    if (seen.add(head)) {
                        for (c in combos) out.add(LexiconHit(c + head, tot, prior + hl))
                    }
                }
                i++
            }
        }
        return out
    }

    private fun wordAt(i: Int) = String(blob, wordOffset[i], wordOffset[i + 1] - wordOffset[i], Charsets.UTF_8)

    /** Is [word] in the word list, exactly as written? */
    fun containsWord(word: String): Boolean {
        val seq = KeyFold.keySequence(word, "qwertz") ?: return false
        var node = 0
        for (k in seq) {
            node = child(node, k)
            if (node < 0) return false
        }
        var lo = 0
        var hi = wordNode.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (wordNode[mid] < node) lo = mid + 1 else hi = mid
        }
        var i = lo
        while (i < wordNode.size && wordNode[i] == node) {
            if (wordAt(i) == word) return true
            i++
        }
        return false
    }

    /** Index of the first word entry of [node] (entries are sorted by node, best first), or -1. */
    private fun firstWordOf(node: Int): Int {
        var lo = 0
        var hi = wordNode.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (wordNode[mid] < node) lo = mid + 1 else hi = mid
        }
        return if (lo < wordNode.size && wordNode[lo] == node) lo else -1
    }

    /** Best log frequency of any word at or below each node (children have larger ids than their parent). */
    private val subtreeMax: FloatArray by lazy {
        val m = FloatArray(nodeKey.size) { Float.NEGATIVE_INFINITY }
        for (i in wordNode.indices.reversed()) m[wordNode[i]] = max(m[wordNode[i]], wordLogFreq[i])
        for (n in nodeKey.size - 1 downTo 0) {
            for (c in firstChild[n] until firstChild[n + 1]) if (m[c] > m[n]) m[n] = m[c]
        }
        m
    }

    /**
     * Word completion: the most frequent words whose key sequence starts with [prefix] and that pass
     * [accept], best first, as (word, log frequency). Best-first search over the subtree maxima, so only
     * a small part of the trie is visited even for a one-letter prefix.
     */
    fun topWordsUnder(prefix: IntArray, k: Int, accept: (String) -> Boolean, maxVisits: Int = 20_000): List<Pair<String, Double>> {
        var node = 0
        for (key in prefix) {
            node = child(node, key)
            if (node < 0) return emptyList()
        }
        val sm = subtreeMax
        // entries: node >= 0 (bound = subtree max) or word -(index + 1) (exact log frequency)
        val queue = java.util.PriorityQueue<Pair<Float, Int>>(64, compareByDescending { it.first })
        if (sm[node] > Float.NEGATIVE_INFINITY) queue.add(sm[node] to node)
        val out = ArrayList<Pair<String, Double>>(k)
        var visits = 0
        while (queue.isNotEmpty() && out.size < k && visits++ < maxVisits) {
            val (score, e) = queue.poll()!!
            if (e < 0) {
                val w = wordAt(-e - 1)
                if (accept(w)) out.add(w to score.toDouble())
                continue
            }
            var i = firstWordOf(e)
            while (i >= 0 && i < wordNode.size && wordNode[i] == e) {
                queue.add(wordLogFreq[i] to -(i + 1))
                i++
            }
            for (c in firstChild[e] until firstChild[e + 1]) {
                if (sm[c] > Float.NEGATIVE_INFINITY) queue.add(sm[c] to c)
            }
        }
        return out
    }

    /** The q-quantile (0..1) of the words' log frequencies, e.g. 0.5 for a typical word. */
    fun logFreqQuantile(q: Double): Double {
        if (wordLogFreq.isEmpty()) return 0.0
        val sorted = wordLogFreq.copyOf()
        sorted.sort()
        val i = (q.coerceIn(0.0, 1.0) * (sorted.size - 1)).toInt()
        return sorted[i].toDouble()
    }

    companion object {
        private const val NEG = -1e30

        // ln(1 + e^-d) for d = 0, 1/64, 2/64, ... up to LSE_MAX (one extra entry for the interpolation)
        private const val LSE_STEPS = 64.0
        private const val LSE_MAX = 20.0
        private val LSE_TABLE = DoubleArray((LSE_MAX * LSE_STEPS).toInt() + 2) { ln1p(exp(-it / LSE_STEPS)) }

        /**
         * A small in-memory trie (no compound parts) over [entries] (word, log frequency), numbered like
         * the file format. Used for the user's own words that the bundled word list lacks. Null if no
         * entry can be swiped.
         */
        fun fromWords(entries: List<Pair<String, Float>>): LexiconTrie? {
            val children = ArrayList<java.util.TreeMap<Int, Int>>()
            children.add(java.util.TreeMap())
            val nodeWords = HashMap<Int, ArrayList<Pair<String, Float>>>()
            for ((w, lf) in entries) {
                val seq = KeyFold.keySequence(w, "qwertz") ?: continue
                var n = 0
                for (k in seq) {
                    var c = children[n][k]
                    if (c == null) {
                        c = children.size
                        children[n][k] = c
                        children.add(java.util.TreeMap())
                    }
                    n = c
                }
                nodeWords.getOrPut(n) { ArrayList() }.add(w to lf)
            }
            if (nodeWords.isEmpty()) return null
            val newId = IntArray(children.size)
            val keys = ArrayList<Int>()
            val firstChild = ArrayList<Int>()
            val order = ArrayList<Int>()
            order.add(0); keys.add(0)
            var head = 0
            while (head < order.size) {
                val n = order[head++]
                firstChild.add(order.size)
                for ((k, c) in children[n]) {
                    newId[c] = order.size
                    order.add(c)
                    keys.add(k)
                }
            }
            firstChild.add(order.size)
            val words = nodeWords.flatMap { (n, ws) -> ws.map { Triple(newId[n], it.first, it.second) } }
                .sortedWith(compareBy<Triple<Int, String, Float>> { it.first }.thenByDescending { it.third })
            val offs = IntArray(words.size + 1)
            val out = java.io.ByteArrayOutputStream()
            for ((i, w) in words.withIndex()) {
                out.write(w.second.toByteArray(Charsets.UTF_8))
                offs[i + 1] = out.size()
            }
            return LexiconTrie(
                ByteArray(keys.size) { keys[it].toByte() },
                firstChild.toIntArray(),
                IntArray(words.size) { words[it].first },
                FloatArray(words.size) { words[it].third },
                offs,
                out.toByteArray(),
                null, IntArray(0), FloatArray(0), IntArray(1), ByteArray(0),
            )
        }

        fun load(bytes: ByteArray): LexiconTrie {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4)
            buf.get(magic)
            require(String(magic, Charsets.US_ASCII) == "SWLX") { "not a lexicon file" }
            val version = buf.int
            require(version == 1 || version == 2) { "unsupported lexicon version" }
            val nNodes = buf.int
            val nWords = buf.int
            val nMods = if (version == 2) buf.int else 0
            val nodeKey = ByteArray(nNodes)
            buf.get(nodeKey)
            buf.position(buf.position() + (4 - nNodes % 4) % 4)
            fun ints(n: Int): IntArray {
                val a = IntArray(n)
                buf.asIntBuffer().get(a)
                buf.position(buf.position() + 4 * n)
                return a
            }
            fun floats(n: Int): FloatArray {
                val a = FloatArray(n)
                buf.asFloatBuffer().get(a)
                buf.position(buf.position() + 4 * n)
                return a
            }
            val firstChild = ints(nNodes + 1)
            val wordNode = ints(nWords)
            val wordLogFreq = floats(nWords)
            val wordOffset = ints(nWords + 1)
            if (version == 1) {
                val blob = ByteArray(buf.remaining())
                buf.get(blob)
                return LexiconTrie(nodeKey, firstChild, wordNode, wordLogFreq, wordOffset, blob,
                    null, IntArray(0), FloatArray(0), IntArray(1), ByteArray(0))
            }
            val wordHeadLp = floats(nWords)
            val modNode = ints(nMods)
            val modLp = floats(nMods)
            val modOffset = ints(nMods + 1)
            val blob = ByteArray(wordOffset[nWords])
            buf.get(blob)
            val modBlob = ByteArray(buf.remaining())
            buf.get(modBlob)
            return LexiconTrie(nodeKey, firstChild, wordNode, wordLogFreq, wordOffset, blob,
                wordHeadLp, modNode, modLp, modOffset, modBlob)
        }
    }
}

// ------------------------------------------------------------------------------------------------ tokenizer

/**
 * BPE tokenizer matching data/lm/de/tokenizer.json: every word starts with "▁", punctuation is always a
 * token of its own, id 0 is the line break, id 1 is "unknown".
 */
class BpeTokenizer private constructor(
    private val vocab: HashMap<String, Int>,
    private val rank: HashMap<String, Int>,
) {
    private val unk = vocab["<unk>"] ?: 1
    private val cache = HashMap<String, IntArray>()

    /** Per token id: does the token start a word (the word marker followed by a letter)? */
    val startsWord: BooleanArray by lazy {
        val out = BooleanArray((vocab.values.maxOrNull() ?: -1) + 1)
        for ((s, i) in vocab) out[i] = s.length > 1 && s[0] == '▁' && s[1].isLetter()
        out
    }

    private fun isPunct(cp: Int): Boolean {
        if ((cp in 33..47) || (cp in 58..64) || (cp in 91..96) || (cp in 123..126)) return true
        return when (Character.getType(cp).toByte()) {
            Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
            Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
            Character.OTHER_PUNCTUATION -> true
            else -> false
        }
    }

    private fun preTokenize(text: String): List<String> {
        var t = text.replace(' ', '▁')
        if (!t.startsWith("▁")) t = "▁$t"
        val pieces = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < t.length) {
            val cp = t.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == '▁'.code) {
                if (cur.isNotEmpty()) pieces.add(cur.toString())
                cur.setLength(0)
                cur.append('▁')
            } else if (isPunct(cp)) {
                if (cur.isNotEmpty()) pieces.add(cur.toString())
                cur.setLength(0)
                pieces.add(String(Character.toChars(cp)))
            } else {
                cur.appendCodePoint(cp)
            }
        }
        if (cur.isNotEmpty()) pieces.add(cur.toString())
        return pieces
    }

    private fun bpe(piece: String): IntArray {
        cache[piece]?.let { return it }
        var sym = ArrayList<String>()
        var i = 0
        while (i < piece.length) {
            val cp = piece.codePointAt(i)
            i += Character.charCount(cp)
            sym.add(String(Character.toChars(cp)))
        }
        while (sym.size > 1) {
            var best = Int.MAX_VALUE
            var bi = -1
            for (k in 0 until sym.size - 1) {
                val r = rank[sym[k] + SEP + sym[k + 1]]
                if (r != null && r < best) {
                    best = r
                    bi = k
                }
            }
            if (bi < 0) break
            val a = sym[bi]
            val b = sym[bi + 1]
            val merged = ArrayList<String>(sym.size)
            var k = 0
            while (k < sym.size) {
                if (k < sym.size - 1 && sym[k] == a && sym[k + 1] == b) {
                    merged.add(a + b)
                    k += 2
                } else {
                    merged.add(sym[k])
                    k++
                }
            }
            sym = merged
        }
        val ids = IntArray(sym.size) { vocab[sym[it]] ?: unk }
        if (cache.size > 20000) cache.clear()
        cache[piece] = ids
        return ids
    }

    /** Same result as the Python tokenizer's encode(text).ids for single-line text. */
    @Synchronized
    fun encode(text: String): IntArray {
        if (text.isEmpty()) return IntArray(0)
        val out = ArrayList<Int>()
        for (piece in preTokenize(text)) {
            for (id in bpe(piece)) out.add(id)
        }
        return out.toIntArray()
    }

    /**
     * Token ids for the text before the cursor as the language model saw text in training: a line break
     * token first and between lines, typographic characters normalised, no trailing space.
     */
    fun contextIds(textBeforeCursor: String, maxTokens: Int): IntArray {
        val sb = StringBuilder(textBeforeCursor.length)
        for (ch in textBeforeCursor) {
            when (ch) {
                '„', '“', '”', '»', '«' -> sb.append('"')
                '‚', '‘', '’', '`', '´' -> sb.append('\'')
                '–', '—', '‐' -> sb.append('-')
                '…' -> sb.append("...")
                ' ', '\t' -> sb.append(' ')
                '\r' -> { /* drop */ }
                else -> sb.append(ch)
            }
        }
        val out = ArrayList<Int>()
        out.add(NL)
        val lines = sb.toString().split('\n')
        for ((i, raw) in lines.withIndex()) {
            val line = raw.trim().replace(MULTI_SPACE, " ")
            if (line.isNotEmpty()) {
                for (id in encode(line)) out.add(id)
            }
            if (i < lines.size - 1 && out[out.size - 1] != NL) out.add(NL)
        }
        val from = max(0, out.size - maxTokens)
        return IntArray(out.size - from) { out[from + it] }
    }

    companion object {
        const val NL = 0
        private const val SEP = "\u0000"
        private val MULTI_SPACE = Regex(" {2,}")

        /** Reads tokenizer.txt: "V M", then V tokens in id order, then M merges "left right". */
        fun load(text: String): BpeTokenizer {
            val lines = text.split('\n')
            val head = lines[0].trim().split(' ')
            val v = head[0].toInt()
            val m = head[1].toInt()
            val vocab = HashMap<String, Int>(v * 2)
            for (i in 0 until v) {
                vocab[lines[1 + i]] = i
            }
            val rank = HashMap<String, Int>(m * 2)
            for (i in 0 until m) {
                val parts = lines[1 + v + i].split(' ')
                rank[parts[0] + SEP + parts[1]] = i
            }
            return BpeTokenizer(vocab, rank)
        }
    }
}

// ------------------------------------------------------------------------------------------------ pipeline

interface EncoderModel {
    /** xy: T pairs in key units -> T rows of 27 log-probabilities. */
    fun run(xy: FloatArray, frames: Int, aspect: Float): FloatArray
}

interface LanguageModel {
    val maxTokens: Int

    /**
     * log P(word, and that the word ends there | context) for each candidate, given as token ids.
     * context: tokens of the text before the word, at least one (the line-break token comes first).
     */
    fun scoreWords(context: IntArray, words: List<IntArray>): DoubleArray

    /**
     * Reads [context] (at least one token) and returns what may follow it, or null if the model file
     * cannot tell (bundles older than v4n have no next-token output).
     */
    fun start(context: IntArray): LmState? = null

    /**
     * log P(word, and that the word ends there | the context of [state]) for each candidate. Same value as
     * [scoreWords], but the context is not read again.
     */
    fun scoreAfter(state: LmState, words: List<IntArray>): DoubleArray = throw UnsupportedOperationException()
}

/**
 * A context the language model has read: [nextLogProbs] is log P(next token | context) per token id, [k]
 * and [v] are the cached keys/values of the [length] context tokens.
 */
class LmState(val nextLogProbs: FloatArray, val k: FloatArray, val v: FloatArray, val length: Int)

class SwipeDecoder(
    private val encoder: EncoderModel,
    private val lm: LanguageModel,
    val lexicon: LexiconTrie,
    val tokenizer: BpeTokenizer,
) {
    // Beam width vs top-1 on the cross-validated real German swipes: 100 -> 90.6%, 150 -> 90.9%, 200 -> 91.0%;
    // 300 and 500 add nothing more. 150 keeps most of the gain for less search time (runs/sw/results.tsv).
    var beam = 150
    var shortlist = 24
    var maxContext = 16
    var lmWeight = 0.8
    var shortlistFreqWeight = 0.6

    /** Subtracted from the score of words that are not in the word list (compounds built by the search). */
    var novelPenalty = 4.0

    /**
     * The user's own words (user dictionary, words picked from the suggestion bar). Null: none, and the
     * decoder behaves exactly like the Python reference. Replaced as a whole from any thread.
     */
    @Volatile
    var userWords: UserWords? = null

    private val typicalLogFreq: Float by lazy { lexicon.logFreqQuantile(0.5).toFloat() }

    /**
     * User words with a score bonus each (log units, added to the final score and to the shortlist
     * ranking). Words missing from the bundled list get a trie of their own so the search can find them.
     */
    class UserWords(val bonus: Map<String, Double>, val extraTrie: LexiconTrie?) {
        fun bonusFor(word: String): Double {
            bonus[word]?.let { return it }
            if (word.isEmpty()) return 0.0
            return bonus[word.substring(0, 1).lowercase(Locale.ROOT) + word.substring(1)] ?: 0.0
        }
    }

    /**
     * Builds [UserWords] from (word, strength 1..255) pairs; strength 255 gives [maxBonus]. Words not in
     * the bundled list get the log frequency of a typical (median) listed word.
     */
    fun buildUserWords(entries: List<Pair<String, Int>>, maxBonus: Double = 2.5): UserWords? {
        val bonus = HashMap<String, Double>()
        for ((w, f) in entries) {
            if (w.isBlank() || w.contains(' ')) continue
            val b = maxBonus * f.coerceIn(1, 255) / 255.0
            if (b > (bonus[w] ?: 0.0)) bonus[w] = b
        }
        if (bonus.isEmpty()) return null
        val typical = typicalLogFreq
        val extra = bonus.keys.filter { isNovel(it) }.map { it to typical }
        return UserWords(bonus, if (extra.isEmpty()) null else LexiconTrie.fromWords(extra))
    }

    private fun isNovel(w: String): Boolean {
        if (lexicon.containsWord(w)) return false
        val decap = w.substring(0, 1).lowercase(Locale.ROOT) + w.substring(1)
        return !lexicon.containsWord(decap)
    }

    /** Ranked cased words for one swipe. contextIds: tokens of the text before the word, line-break token first. */
    fun decode(xy: FloatArray, aspect: Float, contextIds: IntArray): DecodeResult {
        val frames = xy.size / 2
        val t0 = System.nanoTime()
        val logp = encoder.run(xy, frames, aspect)
        val t1 = System.nanoTime()
        val uw = userWords
        var raw = lexicon.decode(logp, frames, beam)
        val extraTrie = uw?.extraTrie
        if (extraTrie != null) raw = raw + extraTrie.decode(logp, frames, beam, compounds = false)
        val hits = if (uw == null) {
            raw.sortedByDescending { it.ctc + shortlistFreqWeight * it.logFreq }
        } else {
            raw.sortedByDescending { it.ctc + shortlistFreqWeight * it.logFreq + uw.bonusFor(it.word) }
        }
        // shortlist: each word as listed and capitalised (a sentence may start here; the language model decides)
        val short = LinkedHashMap<String, Double>()
        for (i in 0 until min(shortlist, hits.size)) {
            val h = hits[i]
            if (!short.containsKey(h.word)) short[h.word] = h.ctc
            val cap = h.word.substring(0, 1).uppercase(Locale.ROOT) + h.word.substring(1)
            if (!short.containsKey(cap)) short[cap] = h.ctc
        }
        val t2 = System.nanoTime()
        if (short.isEmpty()) {
            return DecodeResult(emptyList(), frames, 0, (t1 - t0) / 1e6, (t2 - t1) / 1e6, 0.0)
        }
        val words = short.keys.toList()
        val ctx = if (contextIds.size > maxContext) contextIds.copyOfRange(contextIds.size - maxContext, contextIds.size) else contextIds
        val toks = words.map { tokenizer.encode(it) }
        val room = lm.maxTokens - ctx.size
        val lps = lm.scoreWords(ctx, toks.map { if (it.size > room) it.copyOf(room) else it })
        val cands = ArrayList<Candidate>(words.size)
        for (b in words.indices) {
            val ctc = short[words[b]]!!
            val user = uw?.bonusFor(words[b]) ?: 0.0
            val pen = if (novelPenalty != 0.0 && user == 0.0 && isNovel(words[b])) novelPenalty else 0.0
            cands.add(Candidate(words[b], ctc, lps[b], ctc + lmWeight * lps[b] - pen + user))
        }
        cands.sortByDescending { it.score }
        val t3 = System.nanoTime()
        return DecodeResult(cands, frames, words.size, (t1 - t0) / 1e6, (t2 - t1) / 1e6, (t3 - t2) / 1e6)
    }

    /** Convenience for raw touch input. Null if the keys are not a supported layout. */
    fun decode(points: List<TouchPoint>, keys: List<KeyRect>, textBeforeCursor: String): DecodeResult? {
        if (points.size < 2) return null
        val g = KeyGeometry.from(keys) ?: return null
        if (g.layout != "qwertz") return null         // the bundled lexicon is built for QWERTZ
        val xy = Trace.resample(points, g)
        return decode(xy, g.aspect, tokenizer.contextIds(textBeforeCursor, maxContext))
    }

    private fun lmScores(text: String, words: List<String>): DoubleArray {
        val ctx = tokenizer.contextIds(text, maxContext)
        val room = lm.maxTokens - ctx.size
        return lm.scoreWords(ctx, words.map { tokenizer.encode(it).let { t -> if (t.size > room) t.copyOf(room) else t } })
    }

    /** Shortlist size for word completion before the language model ranks it. */
    var completionShortlist = 20

    /**
     * Language-model scores of completion candidates for one text before the word. While a word is typed
     * that text stays the same and the candidates mostly narrow, so later keystrokes find most or all of
     * their words here and the model scores only the new ones.
     */
    private val completionScores = HashMap<String, Double>()
    private var completionScoresContext: String? = null

    /** How many words the language model scored for the last [complete] call (0: all were known). */
    @Volatile
    var lastCompletionScored = 0
        private set

    private fun completionLmScores(textBefore: String, words: List<String>): DoubleArray = synchronized(completionScores) {
        if (completionScoresContext != textBefore) {
            completionScores.clear()
            completionScoresContext = textBefore
        }
        val unseen = words.filter { !completionScores.containsKey(it) }
        if (unseen.isNotEmpty()) {
            val lps = lmScores(textBefore, unseen)
            for (i in unseen.indices) completionScores[unseen[i]] = lps[i]
        }
        lastCompletionScored = unseen.size
        DoubleArray(words.size) { completionScores[words[it]]!! }
    }

    /**
     * Word completion while tapping: words that start with [typed] (the letters typed so far), ranked by
     * the language model given [textBefore] (the text before the word) plus the user-word bonus.
     * Umlauts and ß need not be typed ("schon" also offers "schön"); if they are, they must match. The
     * case of the typed letters is applied (first capital, or all capitals). [useLm] false (or a
     * [isStale] request) ranks by frequency only. Empty when nothing matches.
     */
    fun complete(typed: String, textBefore: String, max: Int, useLm: Boolean = true, isStale: () -> Boolean = { false }): List<String> {
        if (typed.isEmpty() || !typed.all { it.isLetter() || it == '-' || it == '\'' }) return emptyList()
        val seq = KeyFold.keySequence(typed, "qwertz") ?: return emptyList()
        val tl = typed.lowercase(Locale.GERMAN)
        val exact = tl.any { it in "äöüß" }
        val tf = KeyFold.fold(typed) ?: return emptyList()
        val accept: (String) -> Boolean = { w ->
            if (exact) w.lowercase(Locale.GERMAN).startsWith(tl) else (KeyFold.fold(w)?.startsWith(tf) == true)
        }
        val uw = userWords
        val n = completionShortlist
        val found = ArrayList<Pair<String, Double>>()
        found.addAll(lexicon.topWordsUnder(seq, n, accept))
        uw?.extraTrie?.let { found.addAll(it.topWordsUnder(seq, n, accept)) }
        // apply the typed case; keep the best entry per resulting spelling
        val allCaps = typed.length > 1 && typed == typed.uppercase(Locale.GERMAN)
        val firstCap = typed[0].isUpperCase()
        val best = LinkedHashMap<String, Double>()
        for ((w, lf) in found) {
            val shown = when {
                allCaps -> w.uppercase(Locale.GERMAN)
                firstCap -> w.substring(0, 1).uppercase(Locale.GERMAN) + w.substring(1)
                else -> w
            }
            val s = lf + (uw?.bonusFor(w) ?: 0.0)
            if (s > (best[shown] ?: Double.NEGATIVE_INFINITY)) best[shown] = s
        }
        if (best.isEmpty()) return emptyList()
        val short = best.entries.sortedByDescending { it.value }.take(n).map { it.key }
        if (!useLm || short.size == 1 || isStale()) return short.take(max)
        val lps = completionLmScores(textBefore, short)
        return short.indices.sortedByDescending { lps[it] + (uw?.bonusFor(short[it]) ?: 0.0) }.map { short[it] }.take(max)
    }

    /** Next-word prediction: how many first tokens are followed up, and how many words per token. */
    var predictTokens = 8
    var predictWordsPerToken = 3

    /** The word list is cased, so sentence starts need the capitalised forms of the commonest words. */
    private val predictVocabulary = 20_000
    private val predictCapitalised = 3_000

    /**
     * First token -> the most frequent words that start with it (as listed, and capitalised for the
     * commonest ones), best first. Built on first use: about 23,000 words are tokenised.
     */
    private val wordsByFirstToken: HashMap<Int, ArrayList<String>> by lazy {
        val index = HashMap<Int, ArrayList<String>>()
        fun add(w: String) {
            val ids = tokenizer.encode(w)
            if (ids.isEmpty()) return
            val list = index.getOrPut(ids[0]) { ArrayList(predictWordsPerToken) }
            if (list.size < predictWordsPerToken && !list.contains(w)) list.add(w)
        }
        val top = lexicon.topWordsUnder(IntArray(0), predictVocabulary, { true }, maxVisits = 40 * predictVocabulary)
        for ((rank, e) in top.withIndex()) {
            val w = e.first
            if (w.length < 2 || !w.all { it.isLetter() }) continue
            add(w)
            if (rank < predictCapitalised && w[0].isLowerCase()) add(w.substring(0, 1).uppercase(Locale.GERMAN) + w.substring(1))
        }
        index
    }

    /** Does the one-time work of [complete] and [predictNext] ahead of the first keystroke. */
    fun warmUp() {
        lexicon.topWordsUnder(IntArray(0), 1, { true })
        wordsByFirstToken.size
    }

    /**
     * Next-word prediction: the most likely words to follow [textBefore], best first. The language model
     * reads the text once; its [predictTokens] most likely word-starting tokens select the candidate
     * words (the most frequent words that begin with each), which it then scores in full, plus the
     * user-word bonus. Empty if the model file has no next-token output, or if [isStale].
     */
    fun predictNext(textBefore: String, max: Int, isStale: () -> Boolean = { false }): List<String> {
        val index = wordsByFirstToken
        val ctx = tokenizer.contextIds(textBefore, maxContext)
        if (isStale()) return emptyList()
        val state = lm.start(ctx) ?: return emptyList()
        val lp = state.nextLogProbs
        val starts = tokenizer.startsWord
        // the best word-starting tokens, kept sorted (predictTokens is small)
        val best = IntArray(predictTokens) { -1 }
        for (t in 0 until min(lp.size, starts.size)) {
            if (!starts[t] || !index.containsKey(t)) continue
            var i = best.size
            while (i > 0 && (best[i - 1] < 0 || lp[t] > lp[best[i - 1]])) i--
            if (i == best.size) continue
            for (j in best.size - 1 downTo i + 1) best[j] = best[j - 1]
            best[i] = t
        }
        val words = ArrayList<String>()
        for (t in best) if (t >= 0) words.addAll(index[t]!!)
        if (words.isEmpty() || isStale()) return emptyList()
        val room = lm.maxTokens - ctx.size
        val scores = lm.scoreAfter(state, words.map { tokenizer.encode(it).let { t -> if (t.size > room) t.copyOf(room) else t } })
        val uw = userWords
        return words.indices.sortedByDescending { scores[it] + (uw?.bonusFor(words[it]) ?: 0.0) }.map { words[it] }.take(max)
    }

    /**
     * A compound swiped in two goes ("Flaschen", then "pfand"): if [textBeforeCursor] ends in a word and
     * [word] is the new swipe, returns that word and the joined form, when the language model finds the
     * joined form at least [minGain] more likely than the two words in a row (scripts: joinlm.py).
     * [wordLm]: the language-model score of [word] after [textBeforeCursor] if already known (the
     * decoder's [Candidate.lm] for this swipe), which saves one model run.
     */
    fun joinedForm(textBeforeCursor: String, word: String, minGain: Double, wordLm: Double? = null): Pair<String, String>? {
        if (word.length < 2 || !word.all { it.isLetter() } || word == word.uppercase(Locale.ROOT)) return null
        var i = textBeforeCursor.length
        while (i > 0 && textBeforeCursor[i - 1].isLetter()) i--
        val prev = textBeforeCursor.substring(i)
        if (prev.length < 2) return null
        if (i > 0 && !textBeforeCursor[i - 1].isWhitespace()) return null      // E-Mail-, 3D, ... : leave alone
        val before = textBeforeCursor.substring(0, i)
        val joined = prev + word.lowercase(Locale.ROOT)
        val s1 = lmScores(before, listOf(joined, prev))
        val s2 = wordLm ?: lmScores(textBeforeCursor, listOf(word))[0]
        val gain = s1[0] - (s1[1] + s2)
        return if (gain >= minGain) prev to joined else null
    }
}
