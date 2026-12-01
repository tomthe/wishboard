package dev.patrickgold.florisboard.ime.swipeneural

import ai.onnxruntime.OrtEnvironment
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs the Kotlin decoder on real recorded swipes and compares every stage with what the Python
 * reference pipeline produced (golden.json, written by scripts/export_neural.py). Uses the same model and
 * lexicon files that ship in the app's assets.
 */
class SwipeDecoderGoldenTest {
    private val assets = File("src/german/assets/swipe_neural")
    private val golden: JsonObject by lazy {
        Json.parseToJsonElement(File("src/test/resources/swipe_neural/golden.json").readText(Charsets.UTF_8)).jsonObject
    }
    private val tokenizer: BpeTokenizer by lazy { BpeTokenizer.load(File(assets, "tokenizer.txt").readText(Charsets.UTF_8)) }

    @Test
    fun keySequencesMatchReference() {
        if (!modelFilesPresent()) return
        for (c in golden["key_sequences"]!!.jsonArray) {
            val o = c.jsonObject
            val word = o["word"]!!.jsonPrimitive.content
            val expected = if (o["seq"] is JsonNull) null else o["seq"]!!.jsonArray.map { it.jsonPrimitive.int }
            assertEquals(expected, KeyFold.keySequence(word, "qwertz")?.toList(), "key sequence of $word")
        }
    }

    @Test
    fun tokenizerMatchesReference() {
        if (!modelFilesPresent()) return
        for (c in golden["tokenizer"]!!.jsonArray) {
            val o = c.jsonObject
            val text = o["text"]!!.jsonPrimitive.content
            assertEquals(o["ids"]!!.jsonArray.map { it.jsonPrimitive.int }, tokenizer.encode(text).toList(), "tokens of \"$text\"")
        }
    }

    @Test
    fun decoderMatchesReferenceOnRecordedSwipes() {
        if (!modelFilesPresent()) return
        val env = OrtEnvironment.getEnvironment()
        val decoder = SwipeDecoder(
            OrtEncoder(env, File(assets, "encoder.onnx").readBytes(), 1),
            OrtLanguageModel(env, File(assets, "lm.onnx").readBytes(), 1),
            LexiconTrie.load(File(assets, "lexicon.bin").readBytes()),
            tokenizer,
        )
        val settings = golden["settings"]!!.jsonObject
        decoder.beam = settings["beam"]!!.jsonPrimitive.int
        decoder.shortlist = settings["shortlist"]!!.jsonPrimitive.int
        decoder.maxContext = settings["max_context"]!!.jsonPrimitive.int
        decoder.lmWeight = settings["lm_weight"]!!.jsonPrimitive.double
        decoder.shortlistFreqWeight = settings["shortlist_freq_weight"]!!.jsonPrimitive.double
        settings["novel_penalty"]?.let { decoder.novelPenalty = it.jsonPrimitive.double }
        settings["compound_beam"]?.let { decoder.lexicon.compoundBeam = it.jsonPrimitive.int }
        // the reference searched without emission pruning unless its settings say otherwise
        decoder.lexicon.emitPrune = settings["emit_prune"]?.jsonPrimitive?.float ?: Float.NEGATIVE_INFINITY

        val cases = golden["swipes"]!!.jsonArray
        var maxTraceDiff = 0.0
        var top1Same = 0
        var top5Same = 0
        var top1Correct = 0
        var maxScoreDiff = 0.0
        var contextSame = 0
        val results = ArrayList<DecodeResult>()
        val mismatches = StringBuilder()
        for (pass in 0 until 2) {             // first pass warms up the runtime, second is measured
            results.clear()
            for (c in cases) {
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
                val context = o["context"]!!.jsonPrimitive.content
                val res = decoder.decode(points, keys, context)!!
                results.add(res)
                if (pass == 0) continue

                val g = KeyGeometry.from(keys)!!
                val xy = Trace.resample(points, g)
                val ref = o["xy"]!!.jsonArray
                assertEquals(ref.size * 2, xy.size, "trace length")
                for ((i, p) in ref.withIndex()) {
                    val q = p.jsonArray
                    maxTraceDiff = max(maxTraceDiff, abs(xy[2 * i] - q[0].jsonPrimitive.double))
                    maxTraceDiff = max(maxTraceDiff, abs(xy[2 * i + 1] - q[1].jsonPrimitive.double))
                }
                if (tokenizer.contextIds(context, decoder.maxContext).toList() == o["context_ids"]!!.jsonArray.map { it.jsonPrimitive.int }) {
                    contextSame++
                }
                val top = o["top"]!!.jsonArray.map { it.jsonObject }
                val refWords = top.map { it["word"]!!.jsonPrimitive.content }
                val gotWords = res.candidates.take(refWords.size).map { it.word }
                if (gotWords.firstOrNull() == refWords.first()) top1Same++ else mismatches.append("  top-1: reference ${refWords.first()}, Kotlin ${gotWords.firstOrNull()}\n")
                if (gotWords == refWords) top5Same++
                if (gotWords.firstOrNull() == o["target"]!!.jsonPrimitive.content) top1Correct++
                for (t in top) {
                    val got = res.candidates.firstOrNull { it.word == t["word"]!!.jsonPrimitive.content } ?: continue
                    maxScoreDiff = max(maxScoreDiff, abs(got.score - t["score"]!!.jsonPrimitive.double))
                }
            }
        }
        val n = cases.size
        fun median(xs: List<Double>) = xs.sorted()[xs.size / 2]
        fun p90(xs: List<Double>) = xs.sorted()[(xs.size * 9) / 10]
        val enc = results.map { it.encoderMs }
        val search = results.map { it.searchMs }
        val lm = results.map { it.lmMs }
        val total = results.map { it.encoderMs + it.searchMs + it.lmMs }
        val report = buildString {
            append("swipes: $n\n")
            append("trace: max |difference| to reference ${"%.2e".format(maxTraceDiff)} key units\n")
            append("context tokens identical: $contextSame of $n\n")
            append("top-1 identical to reference: $top1Same of $n\n")
            append("top-5 list identical to reference: $top5Same of $n\n")
            append("max |score difference| on shared top-5 words: ${"%.4f".format(maxScoreDiff)}\n")
            append("top-1 equals the prompted word: $top1Correct of $n\n")
            append("single-thread desktop time per swipe, median / 90th percentile (ms):\n")
            append("  encoder ${"%.1f".format(median(enc))} / ${"%.1f".format(p90(enc))}\n")
            append("  lexicon search ${"%.1f".format(median(search))} / ${"%.1f".format(p90(search))}\n")
            append("  language model ${"%.1f".format(median(lm))} / ${"%.1f".format(p90(lm))}\n")
            append("  total ${"%.1f".format(median(total))} / ${"%.1f".format(p90(total))}\n")
            append("median frames ${results.map { it.frames }.sorted()[n / 2]}, median shortlist ${results.map { it.shortlist }.sorted()[n / 2]}\n")
            append(mismatches)
        }
        File("build").mkdirs()
        File("build/swipe_neural_test_report.txt").writeText(report)
        println(report)
        assertTrue(maxTraceDiff < 1e-3, "resampled trace differs from the reference")
        assertEquals(n, contextSame, "context tokenisation differs from the reference")
        assertTrue(top1Same >= n - 1, "top-1 differs from the reference on more than one swipe")
        assertTrue(maxScoreDiff < 0.05, "scores differ from the reference")
    }

    /** Simulated swipes of words missing from the lexicon: the compound search has to build most of them. */
    @Test
    fun compoundSearchMatchesReference() {
        if (!modelFilesPresent()) return
        val cases = golden["trace_swipes"]?.jsonArray ?: return
        if (cases.isEmpty()) return
        val env = OrtEnvironment.getEnvironment()
        val lexicon = LexiconTrie.load(File(assets, "lexicon.bin").readBytes())
        assertTrue(lexicon.hasCompounds, "lexicon.bin has no compound tables")
        val decoder = SwipeDecoder(
            OrtEncoder(env, File(assets, "encoder.onnx").readBytes(), 1),
            OrtLanguageModel(env, File(assets, "lm.onnx").readBytes(), 1),
            lexicon,
            tokenizer,
        )
        val settings = golden["settings"]!!.jsonObject
        decoder.beam = settings["beam"]!!.jsonPrimitive.int
        decoder.shortlist = settings["shortlist"]!!.jsonPrimitive.int
        decoder.maxContext = settings["max_context"]!!.jsonPrimitive.int
        decoder.lmWeight = settings["lm_weight"]!!.jsonPrimitive.double
        decoder.shortlistFreqWeight = settings["shortlist_freq_weight"]!!.jsonPrimitive.double
        settings["novel_penalty"]?.let { decoder.novelPenalty = it.jsonPrimitive.double }
        settings["compound_beam"]?.let { decoder.lexicon.compoundBeam = it.jsonPrimitive.int }
        // the reference searched without emission pruning unless its settings say otherwise
        decoder.lexicon.emitPrune = settings["emit_prune"]?.jsonPrimitive?.float ?: Float.NEGATIVE_INFINITY
        var top1Same = 0
        var top5Same = 0
        var top1Correct = 0
        var refCorrect = 0
        var maxScoreDiff = 0.0
        val ms = ArrayList<Double>()
        val mismatches = StringBuilder()
        for (c in cases) {
            val o = c.jsonObject
            val ref = o["xy"]!!.jsonArray
            val xy = FloatArray(ref.size * 2)
            for ((i, p) in ref.withIndex()) {
                xy[2 * i] = p.jsonArray[0].jsonPrimitive.float
                xy[2 * i + 1] = p.jsonArray[1].jsonPrimitive.float
            }
            val ctx = o["context_ids"]!!.jsonArray.map { it.jsonPrimitive.int }.toIntArray()
            val res = decoder.decode(xy, o["aspect"]!!.jsonPrimitive.float, ctx)
            ms.add(res.encoderMs + res.searchMs + res.lmMs)
            val top = o["top"]!!.jsonArray.map { it.jsonObject }
            val refWords = top.map { it["word"]!!.jsonPrimitive.content }
            val gotWords = res.candidates.take(refWords.size).map { it.word }
            val target = o["target"]!!.jsonPrimitive.content
            if (gotWords.firstOrNull() == refWords.first()) top1Same++
            else mismatches.append("  top-1: target $target, reference ${refWords.first()}, Kotlin ${gotWords.firstOrNull()}\n")
            if (gotWords == refWords) top5Same++
            if (gotWords.firstOrNull() == target) top1Correct++
            if (refWords.first() == target) refCorrect++
            for (t in top) {
                val got = res.candidates.firstOrNull { it.word == t["word"]!!.jsonPrimitive.content } ?: continue
                maxScoreDiff = max(maxScoreDiff, abs(got.score - t["score"]!!.jsonPrimitive.double))
            }
        }
        val n = cases.size
        val report = buildString {
            append("compound swipes (simulated, words missing from the lexicon): $n\n")
            append("top-1 identical to reference: $top1Same of $n\n")
            append("top-5 list identical to reference: $top5Same of $n\n")
            append("max |score difference| on shared top-5 words: ${"%.4f".format(maxScoreDiff)}\n")
            append("top-1 equals the target: Kotlin $top1Correct, reference $refCorrect of $n\n")
            append("desktop time per swipe, median ${"%.1f".format(ms.sorted()[n / 2])} ms\n")
            append(mismatches)
        }
        File("build").mkdirs()
        File("build/swipe_neural_compound_report.txt").writeText(report)
        println(report)
        assertTrue(top1Same >= n - 1, "top-1 differs from the reference on more than one swipe")
        assertTrue(maxScoreDiff < 0.05, "scores differ from the reference")
    }
}
