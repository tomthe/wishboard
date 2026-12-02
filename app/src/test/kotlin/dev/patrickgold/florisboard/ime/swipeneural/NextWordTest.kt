package dev.patrickgold.florisboard.ime.swipeneural

import ai.onnxruntime.OrtEnvironment
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Next-word prediction with the model files of the app's assets. Needs a bundle whose language model has
 * the next-token output (v4n or later); with an older one the test says so and checks nothing.
 */
class NextWordTest {
    private val assets = File("src/german/assets/swipe_neural")

    @Test
    fun predictsTheNextWord() {
        if (!modelFilesPresent()) return
        val env = OrtEnvironment.getEnvironment()
        val tokenizer = BpeTokenizer.load(File(assets, "tokenizer.txt").readText(Charsets.UTF_8))
        val lm = OrtLanguageModel(env, File(assets, "lm.onnx").readBytes(), 1)
        val decoder = SwipeDecoder(
            OrtEncoder(env, File(assets, "encoder.onnx").readBytes(), 1),
            lm,
            LexiconTrie.load(File(assets, "lexicon.bin").readBytes()),
            tokenizer,
        )
        val ctx = tokenizer.contextIds("Wir sehen uns", decoder.maxContext)
        val state = lm.start(ctx)
        if (state == null) {
            println("SKIPPED: lm.onnx has no next-token output; install a v4n or later bundle")
            return
        }

        // the cached-context scores are the scores the swipe decoder uses
        val words = listOf("morgen", "später", "Montag", "Wiedersehen", "übermorgen").map { tokenizer.encode(it) }
        val direct = lm.scoreWords(ctx, words)
        val cached = lm.scoreAfter(state, words)
        for (i in words.indices) assertTrue(abs(direct[i] - cached[i]) < 1e-3, "score ${direct[i]} vs ${cached[i]}")

        val t0 = System.nanoTime()
        decoder.warmUp()
        println("warm-up %.0f ms".format((System.nanoTime() - t0) / 1e6))
        val cases = listOf(
            "Vielen" to "Dank",
            "Mit freundlichen" to "Grüßen",
            "Sehr geehrte Damen und" to "Herren",
            "Wann kommst du nach" to "Hause",
            "Herzlichen Glückwunsch zum" to "Geburtstag",
        )
        for ((text, expected) in cases) {
            val t1 = System.nanoTime()
            val out = decoder.predictNext(text, 8)
            println("\"%s\" -> %s (%.0f ms)".format(text, out, (System.nanoTime() - t1) / 1e6))
            assertEquals(expected, out.first(), "next word after \"$text\"")
            assertEquals(out.size, out.distinct().size, "no word twice")
        }
        // a sentence start is capitalised
        val start = decoder.predictNext("Ich komme heute etwas später.", 8)
        println("after a full stop -> $start")
        assertTrue(start.isNotEmpty() && start.all { it[0].isUpperCase() }, "capitalised after a full stop: $start")
        // word completion keeps the scores of one word's earlier keystrokes: same result, fewer words scored
        val fresh = decoder.complete("schu", "Ich gehe zur", 8)
        val scoredFresh = decoder.lastCompletionScored
        decoder.complete("x", "other text", 8)                      // another context empties the store
        decoder.complete("sch", "Ich gehe zur", 8)
        val reused = decoder.complete("schu", "Ich gehe zur", 8)
        println("completion of \"schu\": $fresh; words scored fresh $scoredFresh, after \"sch\" ${decoder.lastCompletionScored}")
        assertEquals(fresh, reused)
        assertTrue(decoder.lastCompletionScored < scoredFresh)
        // a stale request does not run the model
        assertTrue(decoder.predictNext("Vielen", 8, isStale = { true }).isEmpty())
    }

    @Test
    fun compoundCheckReusesTheDecodersScore() {
        if (!modelFilesPresent()) return
        val env = OrtEnvironment.getEnvironment()
        val tokenizer = BpeTokenizer.load(File(assets, "tokenizer.txt").readText(Charsets.UTF_8))
        val lm = OrtLanguageModel(env, File(assets, "lm.onnx").readBytes(), 1)
        val decoder = SwipeDecoder(
            OrtEncoder(env, File(assets, "encoder.onnx").readBytes(), 1),
            lm,
            LexiconTrie.load(File(assets, "lexicon.bin").readBytes()),
            tokenizer,
        )
        // the decoder scores the swiped word in a batch with the other candidates, padded to the longest
        val text = "Bring bitte das Flaschen"
        val ctx = tokenizer.contextIds(text, decoder.maxContext)
        val batch = listOf("pfand", "Pfand", "pfandflaschen", "pf", "Pfandautomat").map { tokenizer.encode(it) }
        val inBatch = lm.scoreWords(ctx, batch)[0]
        val alone = lm.scoreWords(ctx, listOf(tokenizer.encode("pfand")))[0]
        assertTrue(abs(inBatch - alone) < 1e-3, "score in batch $inBatch vs alone $alone")
        assertEquals(decoder.joinedForm(text, "pfand", 0.0), decoder.joinedForm(text, "pfand", 0.0, inBatch))
        assertEquals("Flaschen" to "Flaschenpfand", decoder.joinedForm(text, "pfand", 0.0, inBatch))
    }
}
