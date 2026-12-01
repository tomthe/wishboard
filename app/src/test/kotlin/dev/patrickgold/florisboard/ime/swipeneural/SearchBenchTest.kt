package dev.patrickgold.florisboard.ime.swipeneural

import ai.onnxruntime.OrtEnvironment
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test

/**
 * Times the lexicon search alone (the encoder runs once per swipe, beforehand) with the app's settings,
 * on the reference swipes of golden.json (recorded and simulated compound swipes).
 *
 * Writes the shortlist of every swipe to build/search_hits.txt. If build/search_hits_baseline.txt exists (a
 * copy of an earlier run), it reports how far the shortlists moved: a change to the search that should
 * not change results is checked this way.
 */
class SearchBenchTest {
    private val assets = File("src/german/assets/swipe_neural")
    private val golden by lazy {
        Json.parseToJsonElement(File("src/test/resources/swipe_neural/golden.json").readText(Charsets.UTF_8)).jsonObject
    }

    private class Case(val logp: FloatArray, val frames: Int)

    @Test
    fun searchTime() {
        if (!modelFilesPresent()) return
        val env = OrtEnvironment.getEnvironment()
        val encoder = OrtEncoder(env, File(assets, "encoder.onnx").readBytes(), 1)
        val lexicon = LexiconTrie.load(File(assets, "lexicon.bin").readBytes())
        val beam = 150          // SwipeDecoder.beam in the app
        val cases = ArrayList<Case>()
        for (c in golden["swipes"]!!.jsonArray) {
            val o = c.jsonObject
            val keys = o["keys"]!!.jsonArray.map {
                val k = it.jsonObject
                KeyRect(
                    k["label"]!!.jsonPrimitive.content, k["x"]!!.jsonPrimitive.float, k["y"]!!.jsonPrimitive.float,
                    k["w"]!!.jsonPrimitive.float, k["h"]!!.jsonPrimitive.float,
                )
            }
            val points = o["points"]!!.jsonArray.map {
                val p = it.jsonArray
                TouchPoint(p[0].jsonPrimitive.float, p[1].jsonPrimitive.float, p[2].jsonPrimitive.long)
            }
            val g = KeyGeometry.from(keys)!!
            val xy = Trace.resample(points, g)
            cases.add(Case(encoder.run(xy, xy.size / 2, g.aspect), xy.size / 2))
        }
        for (c in golden["trace_swipes"]?.jsonArray ?: emptyList()) {
            val o = c.jsonObject
            val ref = o["xy"]!!.jsonArray
            val xy = FloatArray(ref.size * 2)
            for ((i, p) in ref.withIndex()) {
                xy[2 * i] = p.jsonArray[0].jsonPrimitive.float
                xy[2 * i + 1] = p.jsonArray[1].jsonPrimitive.float
            }
            cases.add(Case(encoder.run(xy, ref.size, o["aspect"]!!.jsonPrimitive.float), ref.size))
        }

        val report = StringBuilder()
        report.append("search only, beam $beam, compound beam ${lexicon.compoundBeam}, ${cases.size} swipes, median of 10 runs each\n")
        // emission pruning thresholds (LexiconTrie.emitPrune); the first, off, writes build/search_hits.txt
        for (prune in listOf(Float.NEGATIVE_INFINITY, -14f, -12f, -10f, -8f, -6f)) {
            lexicon.emitPrune = prune
            repeat(3) { for (c in cases) lexicon.decode(c.logp, c.frames, beam) }       // warm up the JIT
            val passes = 10
            val perSwipe = Array(cases.size) { DoubleArray(passes) }
            for (p in 0 until passes) {
                for ((i, c) in cases.withIndex()) {
                    val t0 = System.nanoTime()
                    lexicon.decode(c.logp, c.frames, beam)
                    perSwipe[i][p] = (System.nanoTime() - t0) / 1e6
                }
            }
            val best = perSwipe.map { it.sorted()[passes / 2] }.sorted()

            // shortlists as the decoder builds them: by ctc + 0.6 * log frequency, first 24
            val lines = ArrayList<String>()
            for ((i, c) in cases.withIndex()) {
                val hits = lexicon.decode(c.logp, c.frames, beam).sortedByDescending { it.ctc + 0.6 * it.logFreq }.take(24)
                lines.add("$i " + hits.joinToString(" ") { "${it.word}:${"%.5f".format(Locale.ROOT, it.ctc)}" })
            }
            File("build").mkdirs()
            if (prune == Float.NEGATIVE_INFINITY) File("build/search_hits.txt").writeText(lines.joinToString("\n") + "\n")

            report.append("emitPrune $prune: per swipe median ${"%.2f".format(Locale.ROOT, best[best.size / 2])} ms, 90th percentile ")
            report.append("${"%.2f".format(Locale.ROOT, best[best.size * 9 / 10])} ms, total ${"%.1f".format(Locale.ROOT, best.sum())} ms\n")
            val baseFile = File("build/search_hits_baseline.txt")
            if (baseFile.exists()) {
                val base = baseFile.readLines().filter { it.isNotBlank() }
                var sameSet = 0
                var sameTop1 = 0
                var maxCtcDiff = 0.0
                for ((i, line) in base.withIndex()) {
                    fun parse(l: String) = l.split(" ").drop(1).filter { it.isNotEmpty() }.associate {
                        val k = it.lastIndexOf(':'); it.substring(0, k) to it.substring(k + 1).toDouble()
                    }
                    val a = parse(line)
                    val b = parse(lines[i])
                    if (a.keys == b.keys) sameSet++
                    if (a.keys.firstOrNull() == b.keys.firstOrNull()) sameTop1++
                    for ((w, v) in a) b[w]?.let { maxCtcDiff = max(maxCtcDiff, abs(it - v)) }
                }
                report.append("    vs baseline: same shortlist $sameSet of ${base.size}, same first entry $sameTop1, ")
                report.append("max |ctc difference| ${"%.5f".format(Locale.ROOT, maxCtcDiff)}\n")
            }
        }
        lexicon.emitPrune = Float.NEGATIVE_INFINITY
        File("build/search_bench_report.txt").writeText(report.toString())
        println(report)
    }
}
